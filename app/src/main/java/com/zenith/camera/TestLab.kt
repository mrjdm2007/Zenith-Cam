package com.zenith.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.camera2.*
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.CamcorderProfile
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.graphics.SurfaceTexture
import java.util.concurrent.Executor

/** How the lab asks the camera for a frame rate. AUTO tries the others in order until one is proven. */
enum class TMethod(val label: String) {
    AUTO("Auto"),
    LISTED("Listed"),        // normal session, an fps range the phone advertises
    HIGHSPEED("Hi-speed"),   // Camera2 constrained high-speed session (the official slow-mo route)
    FORCED("Forced"),        // normal session, fps range [N,N] even though the phone doesn't advertise it
    SCENE("Scene")           // forced range + the legacy HIGH_SPEED_VIDEO scene mode
}

/**
 * "Claude testing": an isolated experimental video recorder, separate from CameraEngine.
 *
 * It opens one lens directly, tries one or more ways to reach the requested frame rate and MEASURES what the
 * sensor really delivers (from frame numbers + sensor timestamps). Only a method that is proven to deliver the
 * requested rate is kept and recorded; failed attempts are deleted. Everything is logged to the Zenith debug log.
 */
class TestLab(private val ctx: Context, private val cm: CameraManager, private val tv: TextureView, private val say: (String) -> Unit) {
    var onPreview: (Size) -> Unit = {}
    var onState: (Boolean) -> Unit = {}          // true once a method is proven and recording; false when finished
    var onSaved: (Uri) -> Unit = {}
    var onFps: (Float, String) -> Unit = { _, _ -> }   // live measured fps while recording
    var onEnd: () -> Unit = {}                   // camera fully closed again; the normal engine may resume
    @Volatile var active = false; private set

    private val th = HandlerThread("zenith-test").apply { start() }
    private val h = Handler(th.looper)
    private val exec = Executor { h.post(it) }
    private val order = listOf(TMethod.LISTED, TMethod.HIGHSPEED, TMethod.FORCED, TMethod.SCENE)

    private class Job(val lens: Lens, val size: Size, val fps: Int, val plan: List<TMethod>, val orient: Int, val audio: Boolean, val eis: Boolean, val dr: Long) {
        var idx = 0
        val ten = dr != STD
        val hevc0 = size.height > 1080 || ten
        var hevc = hevc0
        var flipped = ten   // 10-bit only exists in HEVC, so there is no H.264 fallback for it
        val notes = mutableListOf<String>()
    }
    private var job: Job? = null
    private var dev: CameraDevice? = null; private var sess: CameraCaptureSession? = null
    private var rec: MediaRecorder? = null; private var pfd: ParcelFileDescriptor? = null; private var uri: Uri? = null
    private var surf: Surface? = null
    private var gen = 0; private var recStarted = false; private var committed = false; private var closing = false
    private var winFn = -1L; private var winTs = 0L

    companion object {
        const val STD = 1L; const val HLG = 2L; const val HDR10 = 4L; const val HDR10P = 8L
        fun drName(dr: Long) = when (dr) { HLG -> "10-bit HLG"; HDR10 -> "10-bit HDR10"; HDR10P -> "10-bit HDR10+"; else -> "8-bit" }
    }

    // ---- capability queries ----
    /** Dynamic range profiles the phone offers to apps on this lens (Android 13+). */
    fun drSupported(l: Lens): Set<Long> =
        if (Build.VERSION.SDK_INT >= 33) chars(l).get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles ?: emptySet() else emptySet()
    private fun chars(l: Lens) = cm.getCameraCharacteristics(l.logicalId)
    private fun aeRanges(l: Lens): List<Range<Int>> = chars(l).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()
    private fun listedRange(l: Lens, fps: Int): Range<Int>? = aeRanges(l).filter { it.upper == fps }.maxByOrNull { it.lower }
    private fun hsRange(l: Lens, sz: Size, fps: Int): Range<Int>? {
        val map = chars(l).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        if (map.highSpeedVideoSizes.none { it == sz }) return null
        return map.getHighSpeedVideoFpsRangesFor(sz).filter { it.upper == fps }.maxByOrNull { it.lower }
    }

    /** null = this method can be tried; otherwise the reason it can't. */
    fun why(l: Lens, sz: Size, fps: Int, m: TMethod, dr: Long = STD): String? = runCatching {
        val pre: String? = if (dr == STD) null else if (Build.VERSION.SDK_INT < 33) "10-bit needs Android 13+" else if (dr !in drSupported(l)) "phone doesn't offer ${drName(dr)} to apps on this lens" else if (m == TMethod.HIGHSPEED) "hi-speed sessions can't be 10-bit" else null
        if (pre != null) pre else when (m) {
            TMethod.LISTED -> if (listedRange(l, fps) == null) "no listed $fps fps range" else null
            TMethod.HIGHSPEED -> if (fps < 60) "hi-speed is for 60+ fps" else if (hsRange(l, sz, fps) == null) "phone exposes no hi-speed config for ${sz.height}p $fps" else null
            TMethod.FORCED -> null
            TMethod.SCENE -> {
                val sm = chars(l).get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)
                if (fps < 60) "scene mode is for 60+ fps" else if (CameraMetadata.CONTROL_SCENE_MODE_HIGH_SPEED_VIDEO !in sm) "no high-speed scene mode" else null
            }
            TMethod.AUTO -> null
        }
    }.getOrElse { "query failed: ${it.message}" }

    fun plan(l: Lens, sz: Size, fps: Int, m: TMethod, dr: Long = STD): List<TMethod> {
        val ok = order.filter { why(l, sz, fps, it, dr) == null }
        return if (m == TMethod.AUTO) (if (TMethod.LISTED in ok) ok - TMethod.FORCED else ok) else ok.filter { it == m }
    }

    fun hint(l: Lens, sz: Size, fps: Int, dr: Long = STD): String {
        val sizeOk = runCatching { chars(l).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(MediaRecorder::class.java)?.any { it == sz } == true }.getOrDefault(false)
        val marks = order.joinToString(" · ") { "${it.label} ${if (why(l, sz, fps, it, dr) == null) "✔" else "✘"}" }
        val auto = plan(l, sz, fps, TMethod.AUTO, dr).joinToString(" → ") { it.label }
        val drNote = if (dr != STD && Build.VERSION.SDK_INT >= 33 && dr !in drSupported(l)) "\n${drName(dr)} isn't offered on this lens (offered: ${drSupported(l).map { drName(it) }})" else ""
        return marks + drNote + "\nAuto tries: " + auto.ifBlank { "nothing" } + if (sizeOk) "" else "\n(${sz.height}p isn't a listed recorder size on this lens; it will still be tried)"
    }

    /** Full camera dump for diagnosis (also what to send back when a mode doesn't work). */
    fun describe(l: Lens): String {
        val sb = StringBuilder()
        fun line(s: String) { sb.append(s).append('\n') }
        return runCatching {
            val c = chars(l)
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            line("=== Lens id=${l.logicalId} (${l.ratio}x) · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} ===")
            line("HW level=${c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)} caps=${c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList()} (9 = hi-speed video)")
            line("AE fps ranges: " + aeRanges(l).joinToString(" "))
            val hs = map?.highSpeedVideoSizes ?: emptyArray()
            line("Hi-speed configs: " + if (hs.isEmpty()) "none exposed" else hs.joinToString { s -> "${s.width}x${s.height}" + map!!.getHighSpeedVideoFpsRangesFor(s).joinToString(" ", "[", "]") })
            for (s in listOf(Size(1920, 1080), Size(3840, 2160))) {
                val ok = map?.getOutputSizes(MediaRecorder::class.java)?.contains(s) == true
                val d = if (ok) map!!.getOutputMinFrameDuration(MediaRecorder::class.java, s) else 0L
                line("Recorder ${s.height}p: " + if (!ok) "size NOT listed" else if (d <= 0L) "listed" else "min frame ${"%.1f".format(d / 1e6)} ms = max ${(1e9 / d).toInt()} fps")
            }
            l.logicalId.toIntOrNull()?.let { cid ->
                for ((n, q) in listOf("720p" to CamcorderProfile.QUALITY_HIGH_SPEED_720P, "1080p" to CamcorderProfile.QUALITY_HIGH_SPEED_1080P, "2160p" to CamcorderProfile.QUALITY_HIGH_SPEED_2160P)) {
                    val p = runCatching { if (CamcorderProfile.hasProfile(cid, q)) CamcorderProfile.get(cid, q) else null }.getOrNull()
                    line("Media profile hi-speed $n: " + (p?.let { "${it.videoFrameWidth}x${it.videoFrameHeight} @${it.videoFrameRate} fps" } ?: "none"))
                }
            }
            line("10-bit / dynamic range profiles (1 std, 2 HLG10, 4 HDR10, 8 HDR10+): " + if (Build.VERSION.SDK_INT >= 33) drSupported(l).toString() else "needs Android 13+")
            line("Scene modes: " + c.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)?.toList() + " (7 = high-speed video)")
            line("Video stabilisation modes: " + c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList())
            val rx = Regex("hfr|fps|speed|slow|high|rate|frame|motion", RegexOption.IGNORE_CASE)
            val rk = c.availableCaptureRequestKeys.map { it.name }.filter { !it.startsWith("android.") }
            val sk = (c.availableSessionKeys ?: emptyList()).map { it.name }.filter { !it.startsWith("android.") }
            line("Vendor request keys: ${rk.size}; fps-like: ${rk.filter { rx.containsMatchIn(it) }}")
            line("Vendor session keys: ${sk.size}; fps-like: ${sk.filter { rx.containsMatchIn(it) }}")
            line("All vendor request keys: " + rk.joinToString(" "))
            line("All vendor session keys: " + sk.joinToString(" "))
            sb.toString()
        }.getOrElse { sb.toString() + "\n(dump failed: ${it.message})" }
    }

    // ---- control ----
    fun start(l: Lens, sz: Size, fps: Int, m: TMethod, orient: Int, eis: Boolean, dr: Long = STD) {
        if (active) return
        active = true
        h.post {
            val p = plan(l, sz, fps, m, dr)
            if (p.isEmpty()) { endNow("${m.label} can't do ${sz.height}p $fps ${drName(dr)} on this lens: " + (if (m == TMethod.AUTO) (order.mapNotNull { why(l, sz, fps, it, dr) }.firstOrNull() ?: "nothing to try") else why(l, sz, fps, m, dr) ?: "not applicable")); return@post }
            val audio = fps <= 60 && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            job = Job(l, sz, fps, p, orient, audio, eis, dr)
            DebugLog.w("TEST start lens=${l.logicalId} ${sz.width}x${sz.height} fps=$fps ${drName(dr)} plan=${p.map { it.label }} audio=$audio eis=$eis")
            try { openCam(l) } catch (e: Exception) { endNow("Open failed: ${e.message}") }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCam(l: Lens) { cm.openCamera(l.logicalId, devCb, h) }

    /** Stops: saves the recording if a method was proven, otherwise cancels the test. */
    fun stop() { h.post { if (committed) saveAndEnd() else if (active) endNow("Test cancelled") } }

    private val devCb = object : CameraDevice.StateCallback() {
        override fun onOpened(d: CameraDevice) { dev = d; attempt() }
        override fun onDisconnected(d: CameraDevice) { dev = d; endNow("Camera disconnected") }
        override fun onError(d: CameraDevice, e: Int) { dev = d; endNow("Camera error $e (is another app using it?)") }
        override fun onClosed(d: CameraDevice) { if (closing) finishUp() }
    }

    // ---- one attempt = one method ----
    private fun bitrate(sz: Size, fps: Int): Int {
        val base = when { fps >= 120 -> 45_000_000; fps >= 60 -> 30_000_000; fps >= 30 -> 20_000_000; else -> 16_000_000 }
        return if (sz.height > 1080) minOf((base * 2.5).toInt(), 100_000_000) else base
    }

    private fun previewFor(l: Lens, sz: Size, m: TMethod, fps: Int): Size {
        val map = chars(l).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return sz
        val pool: List<Size> = if (m == TMethod.HIGHSPEED) (hsRange(l, sz, fps)?.let { map.getHighSpeedVideoSizesFor(it) } ?: emptyArray()).toList()
        else (map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()).toList()
        return pool.filter { it.width * sz.height == it.height * sz.width && it.width <= 1280 }.maxByOrNull { it.width } ?: sz
    }

    private fun crop(l: Lens, sz: Size): Rect {
        val ar = chars(l).get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
        var w = ar.width().toFloat(); var hh = w * sz.height / sz.width
        if (hh > ar.height()) { hh = ar.height().toFloat(); w = hh * sz.width / sz.height }
        return Rect((ar.centerX() - w / 2).toInt(), (ar.centerY() - hh / 2).toInt(), (ar.centerX() + w / 2).toInt(), (ar.centerY() + hh / 2).toInt())
    }

    private fun killAttempt(delete: Boolean) {
        runCatching { sess?.stopRepeating() }; runCatching { sess?.close() }; sess = null
        if (recStarted) runCatching { rec?.stop() }
        runCatching { rec?.release() }; rec = null; recStarted = false
        runCatching { surf?.release() }; surf = null
        runCatching { pfd?.close() }; pfd = null
        val u = uri; uri = null
        if (delete && u != null) runCatching { ctx.contentResolver.delete(u, null, null) }
    }

    @Suppress("DEPRECATION")
    private fun attempt() {
        val j = job ?: return; val d = dev ?: return
        val m = j.plan[j.idx]; val my = ++gen
        killAttempt(true); committed = false
        val l = j.lens; val sz = j.size
        say("Trying ${m.label}: ${sz.height}p ${j.fps} fps ${if (j.ten) drName(j.dr) else ""}…")
        try {
            val u = Storage.newVideo(ctx, "_TEST_${sz.height}p${j.fps}${if (j.ten) "_10bit" else ""}_${m.label.replace("-", "")}"); uri = u
            val p = ctx.contentResolver.openFileDescriptor(u, "rw")!!; pfd = p
            val mr = MediaRecorder(); rec = mr
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (j.audio) mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4); mr.setOutputFile(p.fileDescriptor)
            mr.setVideoEncoder(if (j.hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            if (j.ten) mr.setVideoEncodingProfileLevel(if (j.dr == HDR10) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 else if (j.dr == HDR10P) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51)
            if (j.audio) { mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); mr.setAudioEncodingBitRate(128000); mr.setAudioSamplingRate(44100) }
            mr.setVideoSize(sz.width, sz.height); mr.setVideoFrameRate(j.fps); mr.setVideoEncodingBitRate(bitrate(sz, j.fps))
            val so = chars(l).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            mr.setOrientationHint((so - j.orient + 360) % 360)
            mr.prepare()
        } catch (e: Exception) { DebugLog.w("TEST prepare failed: ${e.message}"); codecOrNext("encoder refused ${if (j.hevc) "HEVC" else "H.264"}: ${e.message}"); return }
        val st = tv.surfaceTexture ?: run { endNow("No preview surface"); return }
        val pv = previewFor(l, sz, m, j.fps)
        st.setDefaultBufferSize(pv.width, pv.height); onPreview(pv)
        val sf = Surface(st); surf = sf
        val outs = listOf(sf, rec!!.surface).map { OutputConfiguration(it).also { oc -> if (j.ten && Build.VERSION.SDK_INT >= 33) oc.dynamicRangeProfile = j.dr } }
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (my != gen) { s.close(); return }
                sess = s
                try { request(s, j, m, my) } catch (e: Exception) { DebugLog.w("TEST request failed: ${e.message}"); next("request refused: ${e.message}"); return }
                startRec(j, my)
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { if (my == gen) next("session configuration rejected") }
        }
        try {
            val type = if (m == TMethod.HIGHSPEED) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR
            d.createCaptureSession(SessionConfiguration(type, outs, exec, cb))
        } catch (e: Exception) { DebugLog.w("TEST session failed: ${e.message}"); next("can't configure: ${e.message}") }
    }

    private fun request(s: CameraCaptureSession, j: Job, m: TMethod, my: Int) {
        val d = dev ?: return; val l = j.lens; val c = chars(l)
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        b.addTarget(surf!!); b.addTarget(rec!!.surface)
        val range = (when (m) { TMethod.LISTED -> listedRange(l, j.fps); TMethod.HIGHSPEED -> hsRange(l, j.size, j.fps); else -> null }) ?: Range(j.fps, j.fps)
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        // EIS is the usual silent killer of high frame rates, so it's off unless asked for
        val eisOk = j.eis && m != TMethod.HIGHSPEED && c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(1) == true
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (eisOk) 1 else 0)
        if (m == TMethod.SCENE) { b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE); b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_HIGH_SPEED_VIDEO) }
        if (m != TMethod.HIGHSPEED) {
            if (c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            b.set(CaptureRequest.SCALER_CROP_REGION, crop(l, j.size))
        }
        DebugLog.w("TEST request method=${m.label} range=$range")
        if (m == TMethod.HIGHSPEED) {
            val hs = s as CameraConstrainedHighSpeedCaptureSession
            hs.setRepeatingBurst(hs.createHighSpeedRequestList(b.build()), statCb(my), h)
        } else s.setRepeatingRequest(b.build(), statCb(my), h)
    }

    private fun startRec(j: Job, my: Int) {
        try { rec!!.start(); recStarted = true } catch (e: Exception) { DebugLog.w("TEST rec start failed: ${e.message}"); codecOrNext("encoder failed to start: ${e.message}"); return }
        winFn = -1L
        h.postDelayed({ if (my == gen && !committed) next("no frames or far too slow") }, 4500)
    }

    /** Measures real fps from frame numbers + sensor timestamps; the first 1 s window decides whether the method is kept. */
    private fun statCb(my: Int) = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            if (my != gen || !recStarted) return
            val j = job ?: return
            val fn = res.frameNumber; val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            if (winFn < 0) { winFn = fn; winTs = ts; return }
            val dt = ts - winTs
            if (dt < 1_000_000_000L) return
            val fps = (fn - winFn) * 1e9f / dt
            winFn = fn; winTs = ts
            val m = j.plan[j.idx]
            DebugLog.w("TEST ${m.label} measured ${"%.1f".format(fps)} fps (want ${j.fps})")
            if (committed) { onFps(fps, m.label); return }
            if (fps >= j.fps * 0.88f && fps <= j.fps * 1.15f) {
                committed = true
                say("✔ ${m.label} works: ${"%.1f".format(fps)} fps measured. Recording…")
                onState(true)
            } else next("delivered ${"%.1f".format(fps)} fps, not ${j.fps}")
        }
    }

    private fun codecOrNext(reason: String) {
        val j = job ?: return
        if (!j.flipped) { j.flipped = true; j.hevc = !j.hevc; attempt() } else next(reason)
    }

    private fun next(reason: String) {
        val j = job ?: return
        val m = j.plan[j.idx]
        j.notes += "${m.label}: $reason"; DebugLog.w("TEST ${m.label} failed: $reason")
        j.idx++; j.flipped = j.ten; j.hevc = j.hevc0
        if (j.idx < j.plan.size) attempt()
        else endNow("No method reached ${j.fps} fps on this lens. " + j.notes.joinToString("; ") + ". Open 'Camera info' and send it to Claude.")
    }

    // ---- finishing ----
    private fun saveAndEnd() {
        val u = uri; val j = job; var ok = true
        val label = j?.plan?.getOrNull(j.idx)?.label ?: "?"
        val sz = j?.size
        runCatching { sess?.stopRepeating(); sess?.abortCaptures() }
        if (recStarted) try { rec?.stop() } catch (e: Exception) { ok = false; DebugLog.w("TEST stop failed: ${e.message}") }
        recStarted = false; committed = false
        if (ok && u != null) { Storage.done(ctx, u); uri = null; onSaved(u); if (sz != null) verify(u, label, sz) }
        endNow(if (ok) null else "Recording too short to save")
    }

    private fun verify(u: Uri, label: String, sz: Size) = Thread {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, u)
            val n = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull()
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            val depth = fileDepth(u)
            if (n != null && ms != null && ms > 0) say("Saved ✔ ${sz.width}x${sz.height}: file really is ${"%.1f".format(n * 1000f / ms)} fps ($label)$depth") else say("Saved ✔ ($label)$depth")
        } catch (e: Exception) { say("Saved ✔ ($label)") } finally { runCatching { r.release() } }
    }.start()

    /** Reads the saved file's real encoder profile and colour tag, so "10-bit" is proven and not assumed. */
    private fun fileDepth(u: Uri): String {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(ctx, u, null)
            val f = (0 until ex.trackCount).map { ex.getTrackFormat(it) }.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video") == true } ?: return ""
            val prof = if (f.containsKey(MediaFormat.KEY_PROFILE)) f.getInteger(MediaFormat.KEY_PROFILE) else -1
            val tr = if (f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) f.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val ten = prof == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 || prof == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 || prof == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            val trName = when (tr) { MediaFormat.COLOR_TRANSFER_HLG -> "HLG"; MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ/HDR10"; -1 -> "no colour tag"; else -> "SDR" }
            DebugLog.w("TEST file profile=$prof transfer=$tr")
            " · ${if (ten) "10-bit" else "8-bit"} · $trName"
        } catch (e: Exception) { "" } finally { runCatching { ex.release() } }
    }

    private fun endNow(msg: String?) {
        if (closing) return
        closing = true; gen++
        h.removeCallbacksAndMessages(null)
        killAttempt(!committed)
        msg?.let { say(it); DebugLog.w("TEST end: $it") }
        val d = dev; dev = null
        if (d == null) finishUp() else runCatching { d.close() }.onFailure { finishUp() }
    }

    private fun finishUp() {
        if (!closing) return
        closing = false; job = null; committed = false; active = false
        onState(false); onEnd()
    }
}
