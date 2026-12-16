package com.zenith.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ColorMatrix
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.MediaExtractor
import android.media.MediaCodecList
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.os.Build
import kotlin.math.abs

enum class Mode { PHOTO, VIDEO }

/** Camera2 engine: physical lenses, JPEG/video capture, manual exposure + focus, white balance, stabilisation. */
class CameraEngine(private val ctx: Context, private val tv: TextureView, private val onError: (String) -> Unit) {
    private val cm = ctx.getSystemService(CameraManager::class.java)
    private val probedCameraIds = mutableSetOf<String>()
    val lenses = LensMapper.map(cm)
    val back get() = lenses.filter { !it.front }
    val front get() = lenses.firstOrNull { it.front }
    var onPreview: (Size) -> Unit = {}
    var onSaved: (Uri, Boolean) -> Unit = { _, _ -> }
    var onRecording: (Boolean) -> Unit = {}
    var onReadout: (Int, Long, Float) -> Unit = { _, _, _ -> }
    var onSession: () -> Unit = {}

    private val ref = back.firstOrNull()?.let { cm.getCameraCharacteristics(it.logicalId) }
    val evRange: Range<Int> = ref?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Float = ref?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f

    private val thread = HandlerThread("zenith-cam").apply { start() }
    private val h = Handler(thread.looper)
    private val RT = listOf(4 to 3, 16 to 9, 16 to 10)
    private var dev: CameraDevice? = null; private var sess: CameraCaptureSession? = null; private var devId: String? = null
    private var surface: Surface? = null; private var reader: ImageReader? = null
    @Volatile var raw10Enabled = false
    private var recorder: MediaRecorder? = null; private var recPfd: ParcelFileDescriptor? = null; private var recUri: Uri? = null
    private var recStarted = false; private var gen = 0
    // Session replacement is serialized: the next session is not created until the previous
    // session reports onClosed, avoiding overlapping camera-HAL configurations.
    private var sessionCreating = false
    private var sessionClosing = false
    private var pendingSessionStart = false
    private var pendingCloseAll = false
    private var pendingOpen: Pair<Lens, Float>? = null
    private var deviceClosePending = false
    private var hfpsRequestLogged = false
    private var smvrFrameDurationSamples = 0L
    private var lens: Lens? = null; private var zoom = 1f; private var ev = 0; private var af: MeteringRectangle? = null
    private var ratio = 0; private var mode = Mode.PHOTO; private var resIdx = 0; private var uhd = false
    private var isoManual = 0; private var shutNs = 0L; private var wb = 0; private var mf = false; private var focus = 0f
    var stab = -1; private set
    @Volatile private var vertical = true
    @Volatile var recording = false; private set
    @Volatile var wantFps = 30
    @Volatile var orientation = 0
    @Volatile var look: ColorMatrix? = null
    @Volatile var previewMax = 1280; @Volatile var jpegQ = 95
    @Volatile var flash = 0; @Volatile var night = false; @Volatile var antiband = 3   // flash: 0 off, 1 auto, 2 on, 3 torch
    private var faceAf: MeteringRectangle? = null
    @Volatile var hdr = false
    @Volatile var videoHdr = false
    /** Request a 10-bit HEVC Main10 bitstream at the default 1080p30 video setting.
     * This does not imply the camera HAL supplied native 10-bit frames. */
    @Volatile var videoMain10 = false
    // Preserve the user's ordinary video settings while HDR forces 1080p30.
    private var preHdrFps = 30
    private var preHdrUhd = false
    private var hdrWant = false; private val hdrShots = mutableListOf<ByteArray>()
    @Volatile private var lastIso = 0; @Volatile private var lastNs = 0L; @Volatile private var lastFocusD = 0f
    private var lockIso = 0; private var lockNs = 0L; private var lockEv = 0; private var lastRd = 0L
    // Camera-result timestamps let us distinguish 120fps sensor delivery from a 30fps encoder output.
    private var smvrSensorFirstNs = 0L
    private var smvrSensorLastNs = 0L
    private var smvrSensorFrames = 0L
    private var smvrFrameDurationSumNs = 0L
    private var smvrFrameDurationMinNs = Long.MAX_VALUE
    private var smvrFrameDurationMaxNs = 0L

    private fun eff() = if (mode == Mode.VIDEO && vertical) 1 else ratio
    private fun chars(l: Lens) = cm.getCameraCharacteristics(l.logicalId)
    private fun <T> g(l: Lens, k: CameraCharacteristics.Key<T>): T? =
        l.physicalId?.let { runCatching { cm.getCameraCharacteristics(it).get(k) }.getOrNull() } ?: chars(l).get(k)
    private fun rot(l: Lens): Int {
        val so = chars(l).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        return if (l.front) (so + orientation) % 360 else (so - orientation + 360) % 360
    }

    // ---- capability queries (used by the UI) ----
    /** Microphone level 0..32767 while recording (for the on-screen meter). */
    fun audioLevel(): Int = if (recording && recStarted) runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0) else 0
    /** True only when the selected camera advertises an AE FPS range ending at 60. */
    fun supports60(l: Lens): Boolean = supportedAeFpsRanges(l).any { it.upper == 60 }

    /**
     * HLG10 is a combined HDR + 10-bit dynamic-range profile. Keep this main-camera-only:
     * the requested feature is for the 1x sensor, not a zoom crop or auxiliary lens.
     */
    fun supportsHlg10(l: Lens): Boolean = !l.front && l.ratio <= 1.1f &&
        Build.VERSION.SDK_INT >= 33 && runCatching {
            val profiles = chars(l).get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles.orEmpty()
            DynamicRangeProfiles.HLG10 in profiles &&
                hevcMain10ProfileLevel(Size(1920, 1080), 30) != null
        }.getOrDefault(false)

    fun setVideoHdr(enabled: Boolean) = h.post {
        if (!recording && videoHdr != enabled) {
            if (enabled) { preHdrFps = wantFps; preHdrUhd = uhd; wantFps = 30; uhd = false }
            else { wantFps = preHdrFps; uhd = preHdrUhd }
            videoHdr = enabled
            DebugLog.w(if (enabled) "HLG10 video mode: forcing 1920x1080@30" else "HLG10 video mode disabled: restoring ${wantFps}fps")
            startSession()
        }
    }

    /** Select HEVC Main10 encoding and lock video output to 1920x1080 at 30fps. */
    fun setVideoMain10(enabled: Boolean) = h.post {
        if (!recording && videoMain10 != enabled) {
            videoMain10 = enabled
            if (enabled) { wantFps = 30; uhd = false }
            DebugLog.w("HEVC Main10 request=$enabled; 1080p30=${enabled}")
            startSession()
        }
    }

    /** Returns a real MediaRecorder output size for the requested standard frame rate. */
    fun supportedVideoSize(l: Lens, fps: Int): Size? {
        if (supportedAeFpsRanges(l).none { it.upper == fps }) return null
        val outputs = runCatching {
            g(l, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(MediaRecorder::class.java)?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        return listOf(Size(1920, 1080), Size(1280, 720))
            .firstOrNull { it in outputs }
    }

    /** Exact MediaTek SMVR tuple advertised by this camera for the requested stream. */
    fun supportedSmvrMode(l: Lens, size: Size, fps: Int): MtkSmvrMode? =
        MtkHighFpsProbe.findSmvrMode(cm, l.physicalId ?: l.logicalId, size, fps)

    /** Exact constrained-high-speed mode advertised by the camera HAL. */
    fun supportsHighSpeed(l: Lens, size: Size, fps: Int): Boolean = runCatching {
        val map = g(l, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@runCatching false
        size in map.highSpeedVideoSizes && map.getHighSpeedVideoFpsRangesFor(size).any { it.lower == fps && it.upper == fps }
    }.getOrDefault(false)

    /**
     * Some HALs expose 120fps as an ordinary AE target range rather than a
     * constrained-high-speed configuration. Only permit this fallback when
     * both the exact AE range and the 1920x1080 MediaRecorder stream are advertised.
     */
    fun supportsRegularFps(l: Lens, size: Size, fps: Int): Boolean = runCatching {
        val ae120 = supportedAeFpsRanges(l).any { it.upper == fps }
        val map = g(l, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@runCatching false
        val recorderSize = map.getOutputSizes(MediaRecorder::class.java)?.any {
            it.width == size.width && it.height == size.height
        } == true
        ae120 && recorderSize
    }.getOrDefault(false)

    fun highSpeedModes(l: Lens): List<Pair<Size, Range<Int>>> = runCatching {
        val map = g(l, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@runCatching emptyList()
        map.highSpeedVideoSizes.flatMap { size ->
            map.getHighSpeedVideoFpsRangesFor(size).map { size to it }
        }
    }.getOrDefault(emptyList())

    /** Standard AE target FPS ranges; distinct from constrained high-speed stream configurations. */
    fun supportedAeFpsRanges(l: Lens): List<Range<Int>> {
        val id = l.physicalId ?: l.logicalId
        return runCatching {
            cm.getCameraCharacteristics(id)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList()
        }.getOrNull().orEmpty()
    }

    /** Read-only MediaTek HFPS/SMVR and constrained-high-speed diagnostic. */
    fun probeHighFpsCapabilities(l: Lens): String {
        val id = l.physicalId ?: l.logicalId
        val report = MtkHighFpsProbe.inspect(cm, l.logicalId, l.physicalId)
        if (probedCameraIds.add(id)) report.lineSequence().forEach { DebugLog.w(it) }
        return report
    }
    fun isoRange(l: Lens): Range<Int>? = g(l, CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    fun shutRange(l: Lens): Range<Long>? = g(l, CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    fun minFocus(l: Lens): Float = g(l, CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    fun focusNorm(l: Lens): Float = if (minFocus(l) > 0) (lastFocusD / minFocus(l)).coerceIn(0f, 1f) else 0f
    fun wbModes(l: Lens): List<Int> { val a = chars(l).get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList() ?: listOf(1); return listOf(1, 5, 6, 2, 3, 8).filter { it in a } }
    /** 0 OIS, 1 EIS, 2 OIS+EIS, 3 EIS-only */
    fun stabModes(l: Lens): List<Int> {
        val ois = g(l, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(1) == true
        val eis = chars(l).get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(1) == true
        return buildList { if (ois) add(0); if (eis) { add(1); if (ois) add(2); add(3) } }
    }
    private fun psizes(l: Lens, ri: Int): List<Size> {
        val (rw, rh) = RT[ri]
        val all = (g(l, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()).toList()
        val a = all.filter { it.width * rh == it.height * rw }.ifEmpty { all }.sortedByDescending { it.width.toLong() * it.height }
        return a.filter { it.width.toLong() * it.height >= 6_000_000 }.ifEmpty { a.take(1) }
    }
    fun photoSizes(): List<Size> = lens?.let { psizes(it, ratio) } ?: emptyList()
    fun supportsRaw10(l: Lens): Boolean = Build.VERSION.SDK_INT >= 23 && runCatching {
        val id = l.physicalId ?: l.logicalId
        val c = cm.getCameraCharacteristics(id)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW10).orEmpty()
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps && sizes.isNotEmpty()
    }.getOrDefault(false)

    // ---- setters ----
    @SuppressLint("MissingPermission")
    fun open(l: Lens, z: Float) = h.post {
        lens = l; zoom = z; af = null; faceAf = null
        probeHighFpsCapabilities(l)
        val hdrProbe = MtkHdrProbe.inspect(cm, l.logicalId, l.physicalId)
        hdrProbe.lineSequence().forEach { DebugLog.w(it) }
        if (devId == l.logicalId && dev != null) {
            startSession()
        } else {
            pendingOpen = l to z
            closeAll(keepPendingOpen = true)
            if (!pendingCloseAll) {
                val next = pendingOpen
                pendingOpen = null
                if (next != null) openDevice(next.first, next.second)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openDevice(l: Lens, z: Float) {
        lens = l; zoom = z; devId = l.logicalId
        val openGeneration = gen
        try {
            cm.openCamera(l.logicalId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (openGeneration != gen || devId != d.id || pendingCloseAll) {
                        DebugLog.w("Ignoring stale camera open: id=${d.id} openGeneration=$openGeneration currentGeneration=$gen")
                        d.close(); return
                    }
                    dev = d
                    DebugLog.w("CameraDevice opened: id=${d.id} generation=$gen")
                    startSession()
                }
                override fun onDisconnected(d: CameraDevice) {
                    if (dev !== d) { DebugLog.w("Ignoring stale camera disconnect: id=${d.id}"); d.close(); return }
                    DebugLog.w("CameraDevice disconnected: id=${d.id} generation=$gen")
                    if (dev === d) {
                        dev = null
                        sess?.let { sessionClosing = true; it.close() }
                    }
                    d.close()
                    onError("Camera disconnected (see Zenith log)")
                }
                override fun onError(d: CameraDevice, e: Int) {
                    if (dev !== d) { DebugLog.w("Ignoring stale camera error: id=${d.id} code=$e"); d.close(); return }
                    DebugLog.w("CameraDevice error: id=${d.id} code=$e generation=$gen")
                    if (dev === d) dev = null
                    d.close(); onError("Camera error $e")
                }
                override fun onClosed(d: CameraDevice) {
                    DebugLog.w("CameraDevice closed: id=${d.id} generation=$gen")
                    if (deviceClosePending && d.id == devId) {
                        deviceClosePending = false
                        finishPendingDeviceClose()
                    }
                }
            }, h)
        } catch (e: Exception) { onError("Open failed: ${e.message}") }
    }
    fun setZoom(z: Float) = h.post { zoom = z; repeat() }
    fun setFps(f: Int) = h.post { wantFps = f; repeat() }
    fun setEv(v: Int) = h.post { ev = v; repeat() }
    fun setIso(v: Int) { isoManual = v; h.post { repeat() } }
    fun setShutter(ns: Long) { shutNs = ns; h.post { repeat() } }
    fun setWb(i: Int) { wb = i; h.post { repeat() } }
    fun setMf(b: Boolean) { mf = b; if (b) af = null; h.post { repeat() } }
    fun setFocus(f: Float) { focus = f; h.post { repeat() } }
    fun setStab(s: Int) { stab = s; h.post { repeat() } }
    fun setUhd(b: Boolean) { uhd = b }
    fun setFlashMode(f: Int) { flash = f; h.post { repeat() } }
    fun setNightMode(b: Boolean) { night = b }
    fun setAntibandingMode(m: Int) { antiband = m; h.post { repeat() } }
    fun setVertical(v: Boolean) = h.post { if (vertical != v) { vertical = v; if (mode == Mode.VIDEO && !recording) startSession() } }
    fun setRes(i: Int) = h.post { if (!recording) { resIdx = i; startSession() } }
    fun setMode(m: Mode) = h.post { if (!recording) { mode = m; af = null; startSession() } }
    fun setRatio(r: Int) = h.post { if (!recording) { ratio = r; resIdx = 0; startSession() } }
    fun close() = h.post { closeAll() }
    fun toggleRecord() = h.post { if (recording) finishRec(true) else if (mode == Mode.VIDEO) startRec() }

    private fun releaseSessionOutputs() {
        surface?.release(); surface = null
        reader?.close(); reader = null
    }

    private fun finishPendingDeviceClose() {
        if (deviceClosePending) return
        devId = null
        pendingCloseAll = false
        val next = pendingOpen
        pendingOpen = null
        if (next != null) openDevice(next.first, next.second)
    }

    private fun closeAll(keepPendingOpen: Boolean = false) {
        gen++
        pendingSessionStart = false
        if (!keepPendingOpen) pendingOpen = null
        pendingCloseAll = true
        if (recording) finishRec(false)
        val oldSession = sess
        if (oldSession != null) {
            sessionClosing = true
            oldSession.close()
            return
        }
        if (sessionCreating) return
        releaseSessionOutputs()
        val oldDevice = dev
        if (oldDevice != null) {
            dev = null
            deviceClosePending = true
            oldDevice.close()
            return // Wait for CameraDevice.onClosed before opening another camera.
        }
        finishPendingDeviceClose()
    }

    private fun startSession() {
        if (sessionClosing) { pendingSessionStart = true; return }
        if (sessionCreating) {
            pendingSessionStart = true
            gen++ // invalidate the in-flight configuration; its callback will close it.
            return
        }
        val existing = sess
        if (existing != null) {
            pendingSessionStart = true
            sessionClosing = true
            existing.close()
            return
        }
        val d = dev ?: return; val l = lens ?: return; val my = ++gen
        releaseSessionOutputs()
        val st = tv.surfaceTexture ?: return
        val (rw, rh) = RT[eff()]
        val map = g(l, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val ps = map.getOutputSizes(SurfaceTexture::class.java).let { a -> a.filter { it.width * rh == it.height * rw && it.width <= previewMax }.maxByOrNull { it.width } ?: a.first() }
        st.setDefaultBufferSize(ps.width, ps.height); onPreview(ps)
        val sf = Surface(st); surface = sf
        val outs = mutableListOf(sf)
        if (mode == Mode.PHOTO) {
            val rawMode = raw10Enabled && supportsRaw10(l)
            val photoFormat = if (rawMode) ImageFormat.RAW10 else ImageFormat.JPEG
            val photoSizes = runCatching { map.getOutputSizes(photoFormat)?.toList().orEmpty() }.getOrDefault(emptyList())
            val js = photoSizes.filter { it.width * rh == it.height * rw }.maxByOrNull { it.width.toLong() * it.height }
                ?: photoSizes.maxByOrNull { it.width.toLong() * it.height }
                ?: run { onError(if (rawMode) "RAW10 output size unavailable" else "No JPEG size available"); return }
            val r = ImageReader.newInstance(js.width, js.height, photoFormat, 3)
            r.setOnImageAvailableListener({ x ->
                val im = x.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    val plane = im.planes[0]; val buffer = plane.buffer
                    val bytes = ByteArray(buffer.remaining()); buffer.get(bytes)
                    if (rawMode) {
                        val meta = "format=RAW10\nwidth=${im.width}\nheight=${im.height}\nrowStride=${plane.rowStride}\npixelStride=${plane.pixelStride}\npacking=Android ImageFormat.RAW10 packed 10-bit Bayer\n"
                        val uri = Storage.saveRaw10(ctx, bytes, meta)
                        DebugLog.w("RAW10 saved: ${im.width}x${im.height} rowStride=${plane.rowStride} pixelStride=${plane.pixelStride} bytes=${bytes.size}")
                        onSaved(uri, false)
                    } else onJpeg(bytes)
                } catch (e: Exception) { DebugLog.w("read failed: ${e.message}"); onError("Saving photo failed") } finally { im.close() }
            }, h)
            reader = r; outs += r.surface
        } else if (recording) outs += recorder!!.surface
        val highSpeedSize = if (mode == Mode.VIDEO && wantFps >= 120) vsize(l) else null
        if (mode == Mode.VIDEO && wantFps == 60 && supportedVideoSize(l, 60) == null) {
            DebugLog.w("60fps unavailable: camera=${l.physicalId ?: l.logicalId} AE_FPS=${supportedAeFpsRanges(l)} recorderSizes=none")
            onError("This lens does not advertise a usable 60fps video mode")
            if (recording) finishRec(false)
            return
        }
        val useHighSpeed = highSpeedSize != null && supportsHighSpeed(l, highSpeedSize, wantFps)
        val useRegularHighFps = mode == Mode.VIDEO && wantFps >= 120 &&
            supportsRegularFps(l, highSpeedSize ?: vsize(l), wantFps)
        val smvr = if (mode == Mode.VIDEO && wantFps >= 120)
            supportedSmvrMode(l, highSpeedSize ?: vsize(l), wantFps) else null
        val useMtkSmvr = smvr != null && !useHighSpeed && !useRegularHighFps
        val useHlg10 = mode == Mode.VIDEO && videoHdr
        val hlgEncoderProfile = if (useHlg10) hevcMain10ProfileLevel(vsize(l), wantFps) else null
        if (useHlg10 && (!supportsHlg10(l) || hlgEncoderProfile == null)) {
            DebugLog.w("HLG 10-bit unavailable: camera=\${l.physicalId ?: l.logicalId} cameraProfile=\${supportsHlg10(l)} HEVCMain10=\${hlgEncoderProfile != null}")
            onError("This camera or encoder does not advertise HLG 10-bit recording")
            return
        }
        if (mode == Mode.VIDEO && wantFps >= 120 && !useHighSpeed && !useRegularHighFps && !useMtkSmvr) {
            DebugLog.w("120fps unavailable: camera=${l.physicalId ?: l.logicalId} size=${highSpeedSize} " +
                "AE_FPS=${supportedAeFpsRanges(l)} constrainedHighSpeed=$useHighSpeed; refusing false 120fps")
            onError("This camera does not advertise a usable 120fps mode")
            if (recording) finishRec(false)
            return
        }
        try {
            DebugLog.w("Session create: camera=${l.logicalId} physical=${l.physicalId} mode=$mode fps=$wantFps " +
                "outputs=${outs.size} constrained=$useHighSpeed regular120=$useRegularHighFps smvr=$smvr")
            sessionCreating = true
            val callback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        sessionCreating = false
                        DebugLog.w("Session configured: camera=${l.logicalId} fps=$wantFps smvr=$useMtkSmvr generation=$my currentGeneration=$gen")
                        if (my != gen || dev !== d || pendingCloseAll) {
                            DebugLog.w("Closing stale configured session: generation=$my currentGeneration=$gen")
                            sessionClosing = true
                            s.close()
                            return
                        }
                        sess = s; repeat(); onSession()
                        if (recording && !recStarted) try { recorder?.start(); recStarted = true; onRecording(true) }
                        catch (e: Exception) { DebugLog.w("rec start: ${e.message}"); onError("Recording failed to start"); finishRec(true) }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        sessionCreating = false
                        DebugLog.w("Session configure failed: camera=${l.logicalId} fps=$wantFps smvr=$smvr outputs=${outs.size} generation=$my")
                        sessionClosing = true
                        s.close()
                        onError("Configuration failed"); if (recording) finishRec(true)
                    }
                    override fun onClosed(s: CameraCaptureSession) {
                        DebugLog.w("Session closed: camera=${l.logicalId} generation=$my")
                        if (sess === s) sess = null
                        sessionClosing = false
                        releaseSessionOutputs()
                        if (pendingCloseAll) {
                            val oldDevice = dev
                            dev = null
                            if (oldDevice != null) {
                                deviceClosePending = true
                                oldDevice.close()
                            } else finishPendingDeviceClose()
                        } else if (pendingSessionStart) {
                            pendingSessionStart = false
                            startSession()
                        }
                    }
                }
            if (useHighSpeed) {
                // Constrained high-speed sessions require the exact advertised stream size/range.
                d.createConstrainedHighSpeedCaptureSession(outs, callback, h)
            } else {
                val cfg = outs.map { outputSurface -> OutputConfiguration(outputSurface).apply {
                    l.physicalId?.let { setPhysicalCameraId(it) }
                    // Keep the TextureView preview SDR; only the encoder input surface is HLG10.
                    // Applying HLG10 to the preview SurfaceTexture can make mixed-output
                    // session configurations fail on devices whose preview path is SDR-only.
                    if (useHlg10 && Build.VERSION.SDK_INT >= 33 && outputSurface === recorder?.surface) {
                        setDynamicRangeProfile(DynamicRangeProfiles.HLG10)
                    }
                } }
                d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, cfg, { h.post(it) }, callback))
            }
        } catch (e: Exception) {
            sessionCreating = false
            DebugLog.w("Session create exception: ${e.javaClass.simpleName}: ${e.message} generation=$my")
            onError("Session failed: ${e.message}")
            if (pendingSessionStart) { pendingSessionStart = false; startSession() }
        }
    }

    /** Photos get the Look baked in; HDR combines the normal and under-exposed frames (Ultra HDR on Android 14+). */
    private fun onJpeg(a: ByteArray) {
        val lk = look
        if (hdrWant) {
            hdrShots += a
            if (hdrShots.size < 2) return
            val n = hdrShots[0]; val u = hdrShots[1]; hdrShots.clear(); hdrWant = false
            Thread {
                try { val hu = Processor.hdr(ctx, n, u, lk); if (Build.VERSION.SDK_INT >= 34 && !Processor.verifyHdr(ctx, hu)) onError("HDR gain map not embedded; saved as fused SDR"); onSaved(hu, false) }
                catch (e: Throwable) { DebugLog.w("hdr failed: ${e.message}"); onError("HDR failed, saved a normal photo"); runCatching { onSaved(Processor.photo(ctx, n, lk), false) } }
            }.start()
        } else Thread {
            try { onSaved(Processor.photo(ctx, a, lk), false) } catch (e: Throwable) { DebugLog.w("save failed: ${e.message}"); onError("Saving photo failed") }
        }.start()
    }

    /** Crop region matches the output aspect ratio (a mismatch stretches the preview on FREEFORM-crop devices). */
    private fun crop(l: Lens): Rect {
        val ar = chars(l).get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
        val (rw, rh) = RT[eff()]
        var w = ar.width().toFloat(); var hh = w * rh / rw
        if (hh > ar.height()) { hh = ar.height().toFloat(); w = hh * rw / rh }
        val f = (zoom / l.ratio).coerceAtLeast(1f); w /= f; hh /= f
        return Rect((ar.centerX() - w / 2).toInt(), (ar.centerY() - hh / 2).toInt(), (ar.centerX() + w / 2).toInt(), (ar.centerY() + hh / 2).toInt())
    }

    /** Exposure: manual ISO/shutter if set; else, while recording, exposure is locked at record start and EV scales it. */
    private fun ae(b: CaptureRequest.Builder, l: Lens) {
        var iso = 0; var ns = 0L
        if (isoManual > 0 || shutNs > 0) { iso = if (isoManual > 0) isoManual else lastIso; ns = if (shutNs > 0) shutNs else lastNs }
        else if (recording && lockNs > 0) {
            ns = (lockNs * Math.pow(2.0, (ev - lockEv) * evStep.toDouble())).toLong(); iso = lockIso
            val fr = 1_000_000_000L / wantFps
            if (ns > fr) { iso = (iso * ns.toDouble() / fr).toInt(); ns = fr }
        }
        val highFpsIntervalNs = if (recording && mode == Mode.VIDEO && wantFps >= 120) 1_000_000_000L / wantFps else 0L
        if (highFpsIntervalNs > 0L) {
            // Request the target cadence independently of manual/automatic exposure.
            // CaptureResult.SENSOR_FRAME_DURATION below verifies what the HAL actually applies.
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, highFpsIntervalNs)
        }
        if (iso > 0 && ns > 0) {
            val smvrIntervalNs = highFpsIntervalNs
            if (smvrIntervalNs > 0L && ns > smvrIntervalNs) {
                iso = (iso.toDouble() * ns.toDouble() / smvrIntervalNs).toInt()
                ns = smvrIntervalNs
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoRange(l)?.let { iso.coerceIn(it.lower, it.upper) } ?: iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutRange(l)?.let { ns.coerceIn(it.lower, it.upper) } ?: ns)
        } else b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
    }

    private fun base(b: CaptureRequest.Builder, l: Lens) {
        val rs = chars(l).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray<Range<Int>>()
        val t = if (mode == Mode.VIDEO) wantFps else 30
        (rs.filter { it.upper == t }.maxByOrNull { it.lower } ?: rs.filter { it.upper == 30 }.maxByOrNull { it.lower })?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        // The presence of MTK_HFPS_MODE is not a usable capability declaration.
        // GXVcam's MT6878 notes warn that injecting this key without Motorola's
        // proprietary HAL session can produce invalid/zero YUV. Do not guess a value.
        if (recording && mode == Mode.VIDEO && wantFps == 60 && !hfpsRequestLogged) {
            val keyName = "com.mediatek.streamingfeature.hfpsMode"
            val available = runCatching { chars(l).availableCaptureRequestKeys.any { it.name == keyName } }.getOrDefault(false)
            DebugLog.w("MediaTek HFPS diagnostic only: camera=${l.physicalId ?: l.logicalId} requestKeyExposed=$available; no undocumented value injected")
            hfpsRequestLogged = true
        }
        if (recording && mode == Mode.VIDEO && wantFps >= 120) {
            val size = vsize(l)
            val smvr = supportedSmvrMode(l, size, wantFps)
            if (smvr != null) {
                // Motorola's stock Camera uses an AE range of [30, maxFps] for SMVR
                // and sets the vendor request value to [maxFps, customBatchNum].
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, smvr.maxFps))
                val requestKey = CaptureRequest.Key<IntArray>(
                    MtkHighFpsProbe.SMVR_REQUEST_KEY, IntArray::class.java
                )
                b.set(requestKey, intArrayOf(smvr.maxFps, smvr.batchNum))
                if (probedCameraIds.add("smvr-request-${l.physicalId ?: l.logicalId}")) {
                    DebugLog.w("SMVR recording request enabled: camera=${l.physicalId ?: l.logicalId} size=${smvr.size} fps=${smvr.maxFps} batch=${smvr.batchNum} AE=[30,${smvr.maxFps}]")
                }
            }
        }
        b.set(CaptureRequest.SCALER_CROP_REGION, crop(l))
        ae(b, l)
        val highFpsRecording = recording && mode == Mode.VIDEO && wantFps >= 120
        if (!highFpsRecording && chars(l).get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)?.contains(1) == true)
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, 1)
        if (chars(l).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)?.contains(antiband) == true) b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, antiband)
        if (flash == 3 && g(l, CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        b.set(CaptureRequest.CONTROL_AWB_MODE, wbModes(l).getOrElse(wb) { 1 })
        if (mf && minFocus(l) > 0) { b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF); b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus * minFocus(l)) }
        else {
            b.set(CaptureRequest.CONTROL_AF_MODE, if (mode == Mode.VIDEO) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            (af ?: faceAf)?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)); b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it)) }
        }
        if (highFpsRecording) {
            // EIS/OIS can restrict high-speed stream combinations on vendor camera HALs.
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        } else if (stab in stabModes(l)) {
            if (stab != 1) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, if (stab == 3) 0 else 1)
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (mode == Mode.VIDEO && stab != 0) 1 else 0)
        }
    }

    private fun builder(): CaptureRequest.Builder? {
        val d = dev ?: return null; val l = lens ?: return null; val sf = surface ?: return null
        return d.createCaptureRequest(if (recording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(sf); if (recording) addTarget(recorder!!.surface); base(this, l)
        }
    }

    private val cb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            res.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            res.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastNs = it }
            if (recording && mode == Mode.VIDEO && wantFps >= 60) {
                val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                if (ts > 0L) {
                    if (smvrSensorFirstNs == 0L) smvrSensorFirstNs = ts
                    smvrSensorLastNs = ts
                    smvrSensorFrames++
                    val fd = res.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L
                    if (fd > 0L) {
                        smvrFrameDurationSumNs += fd
                        smvrFrameDurationSamples++
                        smvrFrameDurationMinNs = minOf(smvrFrameDurationMinNs, fd)
                        smvrFrameDurationMaxNs = maxOf(smvrFrameDurationMaxNs, fd)
                    }
                }
            }
            lastFocusD = res.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: lastFocusD
            if (af == null && !mf) {   // face AF: follow the largest face unless the user tapped
                val f = res.get(CaptureResult.STATISTICS_FACES)?.maxByOrNull { it.bounds.width() }; val old = faceAf
                if (f == null) { if (old != null) { faceAf = null; h.post { repeat() } } }
                else if (old == null || abs(old.rect.centerX() - f.bounds.centerX()) > f.bounds.width() / 2 || abs(old.rect.centerY() - f.bounds.centerY()) > f.bounds.height() / 2) {
                    val bb = f.bounds; faceAf = MeteringRectangle(bb.left.coerceAtLeast(0), bb.top.coerceAtLeast(0), bb.width(), bb.height(), 800); h.post { repeat() }
                }
            }
            val n = System.currentTimeMillis()
            if (n - lastRd > 250) { lastRd = n; onReadout(lastIso, lastNs, lastFocusD) }
        }
    }

    private fun repeat() {
        if (sessionClosing || sessionCreating || pendingCloseAll) return
        val s = sess ?: return
        try {
            val request = builder() ?: return
            val l = lens ?: return
            val useHighSpeed = mode == Mode.VIDEO && wantFps >= 120 && supportsHighSpeed(l, vsize(l), wantFps)
            if (useHighSpeed) {
                val hs = s as? CameraConstrainedHighSpeedCaptureSession
                    ?: throw IllegalStateException("HAL did not create a constrained high-speed session")
                hs.setRepeatingBurst(hs.createHighSpeedRequestList(request.build()), cb, h)
            } else s.setRepeatingRequest(request.build(), cb, h)
        } catch (e: Exception) { DebugLog.w("repeat failed: ${e.message}"); onError("Camera request failed") }
    }

    /** nx, ny: tap position normalised within the portrait preview. */
    fun tap(nx: Float, ny: Float) = h.post {
        val l = lens ?: return@post; val s = sess ?: return@post; if (mf || sessionClosing || sessionCreating || pendingCloseAll) return@post
        val ar = chars(l).get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!; val c = crop(l)
        val (sx, sy) = if (l.front) (1 - ny) to nx else ny to (1 - nx)
        val x = c.left + sx * c.width(); val y = c.top + sy * c.height(); val hf = ar.width() / 16
        af = MeteringRectangle((x - hf).toInt().coerceIn(0, ar.width() - 2 * hf), (y - hf).toInt().coerceIn(0, ar.height() - 2 * hf), 2 * hf, 2 * hf, 1000)
        try {
            repeat()
            builder()?.let { b -> b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START); s.capture(b.build(), null, h) }
        } catch (e: Exception) { DebugLog.w("tap focus: ${e.message}") }
    }

    fun capture() = h.post {
        val s = sess ?: return@post; val d = dev ?: return@post; val l = lens ?: return@post; val r = reader ?: return@post
        try {
            fun req(shift: Int) = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface); base(this, l)
                if (shift != 0) set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (ev - shift).coerceIn(evRange.lower, evRange.upper))
                if (flash in 1..2 && shift == 0 && g(l, CameraCharacteristics.FLASH_INFO_AVAILABLE) == true)
                    set(CaptureRequest.CONTROL_AE_MODE, if (flash == 2) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                if (night) {   // night photo: 1 s at ISO 1000 (use a tripod)
                    val ex = shutRange(l)?.let { 1_000_000_000L.coerceIn(it.lower, it.upper) } ?: 1_000_000_000L
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_SENSITIVITY, isoRange(l)?.let { 1000.coerceIn(it.lower, it.upper) } ?: 1000)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, ex); set(CaptureRequest.SENSOR_FRAME_DURATION, ex)
                }
                if (!raw10Enabled) { set(CaptureRequest.JPEG_ORIENTATION, rot(l)); set(CaptureRequest.JPEG_QUALITY, jpegQ.toByte()) }
            }.build()
            if (raw10Enabled) {
                if (!supportsRaw10(l)) { onError("RAW10 is not exposed by this camera HAL"); return@post }
                if (hdr || night) onError("RAW10 is a single native sensor frame; HDR/night stacking is unavailable")
                s.capture(req(0), null, h)
            } else if (hdr && !night && isoManual == 0 && shutNs == 0L && evStep > 0f) { hdrShots.clear(); hdrWant = true; s.captureBurst(listOf(req(0), req(Math.round(2f / evStep))), null, h) }
            else s.capture(req(0), null, h)
        } catch (e: Exception) { DebugLog.w("capture failed: ${e.message}"); onError("Capture failed") }
    }

    private fun vsize(l: Lens): Size {
        if (videoHdr || videoMain10) {
            val hdrSize = Size(1920, 1080)
            val advertised = g(l, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(MediaRecorder::class.java)?.any { it.width == 1920 && it.height == 1080 } == true
            if (!advertised) throw IllegalStateException("10-bit video mode requires an advertised 1920x1080 MediaRecorder stream")
            return hdrSize
        }
        // The MediaTek SMVR 120fps stream is exactly 1920x1080.
        // Telephoto 60fps uses the best advertised standard video size, preferring 1080p.
        if (wantFps == 60) {
            val size = supportedVideoSize(l, 60)
            if (size != null) return size
            onError("60fps is not advertised for this lens")
            return Size(1920, 1080)
        }
        val want = if (wantFps >= 120) Size(1920, 1080) else when (eff()) { 0 -> if (uhd) Size(2880, 2160) else Size(1440, 1080); 2 -> if (uhd) Size(3456, 2160) else Size(1728, 1080); else -> if (uhd) Size(3840, 2160) else Size(1920, 1080) }
        val ok = g(l, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(MediaRecorder::class.java)?.any { it.width == want.width && it.height == want.height } == true
        if (!ok) { onError("${want.width}x${want.height} isn't supported on this lens; using 1080p"); return Size(1920, 1080) }
        return want
    }

    /** Find a real HEVC Main10 encoder profile/level for HLG 10-bit video. */
    private fun hevcMain10ProfileLevel(size: Size, fps: Int): Pair<Int, Int>? = runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals("video/hevc", true) } }
            .firstNotNullOfOrNull { info ->
                val caps = info.getCapabilitiesForType("video/hevc")
                val video = caps.videoCapabilities
                if (video?.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) != true) return@firstNotNullOfOrNull null
                caps.profileLevels.firstOrNull { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
                    ?.let { it.profile to it.level }
            }
    }.getOrNull()

    /** Check actual encoder size/rate support instead of assuming MediaRecorder accepts 1080p120. */
    private fun encoderSupports(mime: String, size: Size, fps: Int): Boolean = runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { it.isEncoder }
            .any { info ->
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    runCatching {
                        info.getCapabilitiesForType(mime).videoCapabilities
                            ?.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) == true
                    }.getOrDefault(false)
            }
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun startRec() {
        val l = lens ?: return
        try {
            val uri = Storage.newVideo(ctx); recUri = uri
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")!!; recPfd = pfd
            val audio = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val vs = vsize(l); val big = vs.height > 1080
            val mr = MediaRecorder()
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (audio) mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4); mr.setOutputFile(pfd.fileDescriptor)
            val avcSupported = encoderSupports("video/avc", vs, wantFps)
            val hevcSupported = encoderSupports("video/hevc", vs, wantFps)
            val main10 = if (videoHdr || videoMain10) hevcMain10ProfileLevel(vs, wantFps) else null
            if (videoHdr && (!supportsHlg10(l) || main10 == null)) throw IllegalStateException("HLG 10-bit camera/HEVC Main10 capability unavailable")
            if (videoMain10 && main10 == null) throw IllegalStateException("This device's HEVC encoder does not expose a 1080p30 Main10 profile")
            val useHevc = videoHdr || videoMain10 || big || (!avcSupported && hevcSupported)
            if (wantFps >= 60) DebugLog.w("Video encoder capability: size=${vs.width}x${vs.height} fps=$wantFps AVC=$avcSupported HEVC=$hevcSupported selected=${if (useHevc) "HEVC" else "AVC"}")
            if (!avcSupported && !hevcSupported) DebugLog.w("No advertised MediaCodec encoder supports ${vs.width}x${vs.height}@$wantFps; MediaRecorder may fail or use a lower cadence")
            mr.setVideoEncoder(if (useHevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            if ((videoHdr || videoMain10) && main10 != null) mr.setVideoEncodingProfileLevel(main10.first, main10.second)
            if (audio) { mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); mr.setAudioEncodingBitRate(128000); mr.setAudioSamplingRate(44100) }
            mr.setVideoSize(vs.width, vs.height); mr.setVideoFrameRate(wantFps)
            mr.setVideoEncodingBitRate(if (wantFps >= 120) 60_000_000 else if (big) (if (wantFps > 30) 80_000_000 else 60_000_000) else (if (wantFps > 30) 28_000_000 else 20_000_000))
            mr.setOrientationHint(rot(l)); mr.prepare()
            if (isoManual == 0 && shutNs == 0L && lastNs > 0) { lockIso = lastIso; lockNs = lastNs; lockEv = ev } else lockNs = 0   // exposure locks at record start
            smvrSensorFirstNs = 0L; smvrSensorLastNs = 0L; smvrSensorFrames = 0L
            smvrFrameDurationSumNs = 0L; smvrFrameDurationSamples = 0L; smvrFrameDurationMinNs = Long.MAX_VALUE; smvrFrameDurationMaxNs = 0L
            hfpsRequestLogged = false
            recorder = mr; recording = true; startSession()
        } catch (e: Exception) {
            DebugLog.w("startRec: ${e.message}"); onError("Can't start recording")
            recUri?.let { runCatching { ctx.contentResolver.delete(it, null, null) } }
            recUri = null; recorder?.release(); recorder = null; runCatching { recPfd?.close() }; recPfd = null; recording = false
        }
    }

    private fun MediaFormat.getIntegerOrNull(key: String): Int? =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

    /**
     * Measures actual encoded video sample cadence. MediaRecorder's configured FPS is only
     * a request; this checks the saved MP4 timestamps and logs the measured average.
     */
    private fun validateEncodedFrameRate(uri: Uri) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(ctx, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: run { DebugLog.w("FPS validation: no video track in $uri"); return }
            extractor.selectTrack(track)
            val trackFormat = extractor.getTrackFormat(track)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
            val profile = trackFormat.getIntegerOrNull(MediaFormat.KEY_PROFILE)
            val transfer = trackFormat.getIntegerOrNull(MediaFormat.KEY_COLOR_TRANSFER)
            val standard = trackFormat.getIntegerOrNull(MediaFormat.KEY_COLOR_STANDARD)
            val range = trackFormat.getIntegerOrNull(MediaFormat.KEY_COLOR_RANGE)
            val main10Profile = profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            DebugLog.w("Video format validation: mime=$mime profile=$profile main10=$main10Profile colorTransfer=$transfer colorStandard=$standard colorRange=$range main10Requested=$videoMain10 hdrRequested=$videoHdr")
            if ((videoHdr || videoMain10) && !main10Profile) {
                DebugLog.w("HEVC Main10 validation FAILED: saved track is not HEVC Main10")
            } else if (videoHdr && transfer != MediaFormat.COLOR_TRANSFER_HLG) {
                DebugLog.w("HLG validation FAILED: output metadata does not confirm HLG transfer")
            } else if (videoHdr) {
                DebugLog.w("HLG10 validation passed: HEVC Main10 + HLG metadata present")
            } else if (videoMain10) {
                DebugLog.w("HEVC Main10 profile is present; native 10-bit camera input is NOT proven because this HAL exposes no standard 10-bit dynamic-range profile")
            }
            var count = 0L
            var firstUs = -1L
            var lastUs = -1L
            while (true) {
                val t = extractor.sampleTime
                if (t < 0L) break
                if (firstUs < 0L) firstUs = t
                lastUs = t
                count++
                if (!extractor.advance()) break
            }
            val measured = if (count > 1 && lastUs > firstUs)
                (count - 1).toDouble() * 1_000_000.0 / (lastUs - firstUs)
            else 0.0
            val fmt = extractor.getTrackFormat(track)
            val declared = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE))
                fmt.getInteger(MediaFormat.KEY_FRAME_RATE) else -1
            val width = fmt.getIntegerOrNull(MediaFormat.KEY_WIDTH)
            val height = fmt.getIntegerOrNull(MediaFormat.KEY_HEIGHT)
            val fileProfile = fmt.getIntegerOrNull(MediaFormat.KEY_PROFILE)
            val colorStandard = fmt.getIntegerOrNull(MediaFormat.KEY_COLOR_STANDARD)
            val colorTransfer = fmt.getIntegerOrNull(MediaFormat.KEY_COLOR_TRANSFER)
            val colorRange = fmt.getIntegerOrNull(MediaFormat.KEY_COLOR_RANGE)
            val isHevcMain10 = fmt.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_HEVC &&
                fileProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            val hlg = colorTransfer == MediaFormat.COLOR_TRANSFER_HLG
            DebugLog.w(
                "Video file validation: uri=$uri mime=${fmt.getString(MediaFormat.KEY_MIME)} size=${width}x$height " +
                    "samples=$count durationUs=${(lastUs - firstUs).coerceAtLeast(0)} " +
                    "measuredAverageFps=${"%.2f".format(java.util.Locale.US, measured)} declaredFps=$declared " +
                    "profile=$profile HEVCMain10=$isHevcMain10 colorStandard=$colorStandard colorTransfer=$colorTransfer " +
                    "HLG=$hlg colorRange=$colorRange requestedFps=$wantFps main10Requested=$videoMain10 hdrRequested=$videoHdr"
            )
            if (videoHdr && (!isHevcMain10 || !hlg || width != 1920 || height != 1080 ||
                    abs(measured - 30.0) > 2.0)) {
                DebugLog.w("HLG10 verification FAILED: output did not prove 1080p30 HEVC Main10 HLG")
            } else if (videoHdr) {
                DebugLog.w("HLG10 verification PASSED: 1920x1080 ~30fps HEVC Main10 with HLG transfer metadata")
            } else if (videoMain10 && (!isHevcMain10 || width != 1920 || height != 1080 ||
                    abs(measured - 30.0) > 2.0)) {
                DebugLog.w("HEVC Main10 verification FAILED: output did not prove 1080p30 Main10")
            } else if (videoMain10) {
                DebugLog.w("HEVC Main10 bitstream verification PASSED at 1080p30; camera-originated 10-bit precision remains unverified")
            }
        } catch (e: Exception) {
            DebugLog.w("FPS validation failed: ${e.message}")
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun finishRec(restart: Boolean) {
        val r = recorder; val u = recUri
        if (wantFps >= 60 && smvrSensorFrames > 1 && smvrSensorLastNs > smvrSensorFirstNs) {
            val sensorFps = (smvrSensorFrames - 1).toDouble() * 1_000_000_000.0 /
                (smvrSensorLastNs - smvrSensorFirstNs)
            val fdSamples = smvrFrameDurationSamples
            val fdAvg = if (fdSamples > 0L) smvrFrameDurationSumNs / fdSamples else 0L
            DebugLog.w("High-FPS sensor cadence: frames=$smvrSensorFrames spanNs=${smvrSensorLastNs - smvrSensorFirstNs} measuredSensorFps=${"%.2f".format(java.util.Locale.US, sensorFps)} frameDurationSamples=$fdSamples frameDurationAvgNs=$fdAvg frameDurationMinNs=${if (smvrFrameDurationMinNs == Long.MAX_VALUE) 0L else smvrFrameDurationMinNs} frameDurationMaxNs=$smvrFrameDurationMaxNs targetFrameDurationNs=${1_000_000_000L / wantFps}")
        } else if (wantFps >= 60) {
            DebugLog.w("High-FPS sensor cadence unavailable: frames=$smvrSensorFrames")
        }
        recording = false; lockNs = 0
        runCatching { sess?.stopRepeating(); sess?.abortCaptures() }
        if (recStarted) runCatching { r?.stop() }.onFailure { DebugLog.w("stop failed: ${it.message}") }
        recStarted = false; r?.release(); recorder = null; runCatching { recPfd?.close() }; recPfd = null; recUri = null
        u?.let {
            Storage.done(ctx, it)
            // Validate the encoded video track from sample timestamps, not the requested recorder FPS.
            Thread {
                validateEncodedFrameRate(it)
            }.start()
            val lk = look
            if (lk != null) { onError("Applying look to video…"); Processor.bakeVideo(ctx, it, lk) { nu -> onSaved(nu, true) } } else onSaved(it, true)
        }
        onRecording(false)
        if (restart) startSession()
    }
}
