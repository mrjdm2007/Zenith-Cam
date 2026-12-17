package com.zenith.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.CamcorderProfile
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer
import java.util.concurrent.Executor

/** How the lab asks the camera for a frame rate. AUTO tries the others in order until one is proven. */
enum class TMethod(val label: String) {
    AUTO("Auto"),
    LISTED("Listed"),        // normal session, an fps range the phone advertises
    HIGHSPEED("Hi-speed"),   // Camera2 constrained high-speed session (the official slow-mo route)
    SMVR("SMVR"),            // MediaTek slow-motion pathway (vendor key + batched requests); proven from the saved file
    HFPS("HFPS"),            // MediaTek high-fps vendor key (streamingfeature.hfpsMode) + forced range
    FORCED("Forced"),        // normal session, fps range [N,N] even though the phone doesn't advertise it
    SCENE("Scene"),          // forced range + the legacy HIGH_SPEED_VIDEO scene mode
    MANUAL("Manual"),        // auto-exposure off, frame duration set by hand
    SOLO("Rec-only"),        // forced range with no preview stream (less bandwidth for the HAL)
    CUSTOM("Custom")         // keys typed by the user in the Custom box
}

/**
 * "Claude testing": an isolated experimental video recorder, separate from CameraEngine.
 *
 * It opens one lens directly, tries one or more ways to reach the requested frame rate and MEASURES what really
 * happens. Normal methods are judged by the sensor's frame numbers and timestamps. Batched slow-motion (SMVR) is
 * judged by the saved file: frames captured per real second. Failed attempts are deleted. Everything is logged.
 */
class TestLab(private val ctx: Context, private val cm: CameraManager, private val tv: TextureView, private val say: (String) -> Unit) {
    var onPreview: (Size) -> Unit = {}
    var onState: (Boolean) -> Unit = {}          // true once a method is proven and recording; false when finished
    var onSaved: (Uri) -> Unit = {}
    var onFps: (Float, String) -> Unit = { _, _ -> }   // live measured fps while recording
    var onEnd: () -> Unit = {}                   // camera fully closed again; the normal engine may resume
    @Volatile var customText = ""                // keys typed in the Custom box
    @Volatile var retime = true                  // also write a real-time copy when the file is stamped as slow motion
    @Volatile var active = false; private set

    private val th = HandlerThread("zenith-test").apply { start() }
    private val h = Handler(th.looper)
    private val exec = Executor { h.post(it) }
    private val order = listOf(TMethod.LISTED, TMethod.HIGHSPEED, TMethod.SMVR, TMethod.HFPS, TMethod.FORCED, TMethod.SCENE, TMethod.MANUAL, TMethod.SOLO)

    companion object {
        const val STD = 1L; const val HLG = 2L; const val HDR10 = 4L; const val HDR10P = 8L
        fun drName(dr: Long) = when (dr) { HLG -> "10-bit HLG"; HDR10 -> "10-bit HDR10"; HDR10P -> "10-bit HDR10+"; else -> "8-bit" }
        const val SMVR_KEY = "com.mediatek.smvrfeature.smvrMode"
        const val SMVR_LIST = "com.mediatek.smvrfeature.availableSmvrModes"
        const val HFPS_KEY = "com.mediatek.streamingfeature.hfpsMode"
    }

    /** One thing to try: a method plus (for the vendor methods) a variant number. */
    private class Step(val m: TMethod, val v: Int = 0, val tag: String = "") { val label get() = if (tag.isBlank()) m.label else "${m.label} $tag" }
    private class SV(val value: Int, val burst: Boolean, val recFps: Int, val range: Int, val tag: String)   // range: 0 = [fps,fps], 1 = [30,30], 2 = not set
    private class CKey(val name: String, val hint: Char, val n: DoubleArray)
    private class Custom(val keys: List<CKey>, val session: Int?, val burst: Int, val range: Range<Int>?, val preview: Boolean)
    private class Ana(val n: Int, val firstUs: Long, val lastUs: Long) { val timeline: Float get() = if (n > 1 && lastUs > firstUs) (n - 1) * 1e6f / (lastUs - firstUs) else 0f }

    private class Job(val lens: Lens, val size: Size, val fps: Int, val steps: List<Step>, val orient: Int, val audio: Boolean, val eis: Boolean, val dr: Long, val custom: Custom?) {
        var idx = 0; var proven = -1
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
    private var winFn = -1L; private var winTs = 0L; private var winCnt = 0; private var lastTs = 0L; private var dbgN = 0; private var loggedRes = false
    private var recT0 = 0L
    private val infoLogged = HashSet<String>()
    private val keyCache = HashMap<String, Pair<Set<String>, Set<String>>>()

    // ---- capability queries ----
    private fun chars(l: Lens) = cm.getCameraCharacteristics(l.logicalId)
    private fun aeRanges(l: Lens): List<Range<Int>> = chars(l).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()
    private fun listedRange(l: Lens, fps: Int): Range<Int>? = aeRanges(l).filter { it.upper == fps }.maxByOrNull { it.lower }
    private fun hsRange(l: Lens, sz: Size, fps: Int): Range<Int>? {
        val map = chars(l).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        if (map.highSpeedVideoSizes.none { it == sz }) return null
        return map.getHighSpeedVideoFpsRangesFor(sz).filter { it.upper == fps }.maxByOrNull { it.lower }
    }
    /** Dynamic range profiles the phone offers to apps on this lens (Android 13+). */
    fun drSupported(l: Lens): Set<Long> =
        if (Build.VERSION.SDK_INT >= 33) chars(l).get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles ?: emptySet() else emptySet()

    private fun keyNames(l: Lens): Pair<Set<String>, Set<String>> = keyCache.getOrPut(l.logicalId) {
        val c = chars(l)
        c.availableCaptureRequestKeys.map { it.name }.toSet() to (c.availableSessionKeys ?: emptyList()).map { it.name }.toSet()
    }
    private fun hasKey(l: Lens, n: String) = keyNames(l).let { n in it.first || n in it.second }
    private fun isSessionKey(l: Lens, n: String) = n in keyNames(l).second

    /** MediaTek's own list of slow-motion modes: groups of (width, height, fps, batch). */
    private fun smvrModes(l: Lens): List<IntArray> = runCatching {
        val a = chars(l).get(CameraCharacteristics.Key(SMVR_LIST, IntArray::class.java)) ?: return@runCatching emptyList<IntArray>()
        a.toList().chunked(4).filter { it.size == 4 }.map { it.toIntArray() }
    }.getOrDefault(emptyList())
    private fun smvrBatch(l: Lens, sz: Size, fps: Int): Int? = smvrModes(l).firstOrNull { it[0] == sz.width && it[1] == sz.height && it[2] == fps }?.get(3)

    private fun smvrVariants(l: Lens, sz: Size, fps: Int, all: Boolean): List<SV> {
        val b = smvrBatch(l, sz, fps) ?: return emptyList()
        val v = listOf(
            SV(1, true, fps, 0, "A: mode 1, burst x$b, [$fps]"),
            SV(1, true, fps, 1, "B: mode 1, burst x$b, [30]"),
            SV(1, true, 30, 1, "C: mode 1, burst x$b, file 30"),
            SV(1, false, fps, 0, "D: mode 1, single, [$fps]"),
            SV(1, false, fps, 1, "E: mode 1, single, [30]"),
            SV(1, true, fps, 2, "F: mode 1, burst, no range"),
            SV(fps, true, fps, 0, "G: mode $fps, burst"),
            SV(b, true, fps, 0, "H: mode $b, burst"),
            SV(2, true, fps, 0, "I: mode 2, burst"))
        return if (all) v else v.take(5)
    }

    /** null = this method can be tried; otherwise the reason it can't. */
    fun why(l: Lens, sz: Size, fps: Int, m: TMethod, dr: Long = STD): String? = runCatching {
        val pre: String? = if (dr == STD) null else if (Build.VERSION.SDK_INT < 33) "10-bit needs Android 13+" else if (dr !in drSupported(l)) "phone doesn't offer ${drName(dr)} to apps on this lens" else if (m == TMethod.HIGHSPEED) "hi-speed sessions can't be 10-bit" else null
        if (pre != null) pre else when (m) {
            TMethod.LISTED -> if (listedRange(l, fps) == null) "no listed $fps fps range" else null
            TMethod.HIGHSPEED -> if (fps < 60) "hi-speed is for 60+ fps" else if (hsRange(l, sz, fps) == null) "phone exposes no hi-speed config for ${sz.height}p $fps" else null
            TMethod.SMVR -> if (smvrBatch(l, sz, fps) == null) "SMVR list has no ${sz.height}p $fps (it has: ${smvrModes(l).joinToString { "${it[1]}p${it[2]}" }.ifBlank { "nothing" }})" else if (!hasKey(l, SMVR_KEY)) "no smvrMode key" else null
            TMethod.HFPS -> if (fps < 60) "hfps is for 60+ fps" else if (!hasKey(l, HFPS_KEY)) "lens has no hfpsMode key" else null
            TMethod.FORCED, TMethod.MANUAL, TMethod.SOLO -> null
            TMethod.SCENE -> {
                val sm = chars(l).get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)
                if (fps < 60) "scene mode is for 60+ fps" else if (CameraMetadata.CONTROL_SCENE_MODE_HIGH_SPEED_VIDEO !in sm) "no high-speed scene mode" else null
            }
            TMethod.CUSTOM -> if (parseCustom(customText) == null) "type some custom keys first" else null
            TMethod.AUTO -> null
        }
    }.getOrElse { "query failed: ${it.message}" }

    fun plan(l: Lens, sz: Size, fps: Int, m: TMethod, dr: Long = STD): List<TMethod> {
        if (m == TMethod.CUSTOM) return if (why(l, sz, fps, m, dr) == null) listOf(m) else emptyList()
        val ok = order.filter { why(l, sz, fps, it, dr) == null }
        return if (m == TMethod.AUTO) (if (TMethod.LISTED in ok) ok - TMethod.FORCED else ok) else ok.filter { it == m }
    }
    private fun steps(l: Lens, sz: Size, fps: Int, m: TMethod, dr: Long): List<Step> = plan(l, sz, fps, m, dr).flatMap { pm ->
        when (pm) {
            TMethod.SMVR -> smvrVariants(l, sz, fps, m == TMethod.SMVR).mapIndexed { i, sv -> Step(pm, i, sv.tag) }
            TMethod.HFPS -> listOf(Step(pm, 0, "= 1"), Step(pm, 1, "= 2"))
            else -> listOf(Step(pm))
        }
    }

    fun hint(l: Lens, sz: Size, fps: Int, dr: Long = STD): String {
        val sizeOk = runCatching { chars(l).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(MediaRecorder::class.java)?.any { it == sz } == true }.getOrDefault(false)
        val marks = (order + TMethod.CUSTOM).joinToString(" · ") { "${it.label} ${if (why(l, sz, fps, it, dr) == null) "✔" else "✘"}" }
        val auto = plan(l, sz, fps, TMethod.AUTO, dr).joinToString(" → ") { it.label }
        val drNote = if (dr != STD && Build.VERSION.SDK_INT >= 33 && dr !in drSupported(l)) "\n${drName(dr)} isn't offered on this lens (offered: ${drSupported(l).map { drName(it) }})" else ""
        return marks + drNote + "\nAuto tries: " + auto.ifBlank { "nothing" } + if (sizeOk) "" else "\n(${sz.height}p isn't a listed recorder size on this lens; it will still be tried)"
    }

    private fun fmtVal(v: Any?): String = (when (v) {
        null -> "null"; is IntArray -> v.contentToString(); is LongArray -> v.contentToString(); is ByteArray -> v.contentToString()
        is FloatArray -> v.contentToString(); is DoubleArray -> v.contentToString(); is BooleanArray -> v.contentToString()
        is Array<*> -> v.contentDeepToString(); else -> v.toString()
    }).take(300)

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
            line("MTK SMVR modes (w,h,fps,batch): " + smvrModes(l).joinToString(" ") { it.contentToString() }.ifBlank { "none" })
            line("smvrMode key: ${hasKey(l, SMVR_KEY)} (session key: ${isSessionKey(l, SMVR_KEY)}) · hfpsMode key: ${hasKey(l, HFPS_KEY)} (session key: ${isSessionKey(l, HFPS_KEY)})")
            for (s in listOf(Size(1280, 720), Size(1920, 1080), Size(3840, 2160))) {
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
            val rk = keyNames(l).first.filter { !it.startsWith("android.") }.sorted()
            val sk = keyNames(l).second.filter { !it.startsWith("android.") }.sorted()
            line("Vendor request keys (${rk.size}): " + rk.joinToString(" "))
            line("Vendor session keys (${sk.size}): " + sk.joinToString(" "))
            line("Vendor characteristics:")
            for (k in c.keys) { val n = k.name; if (!n.startsWith("android.")) line("  $n = " + runCatching { fmtVal(c.get(k)) }.getOrDefault("?")) }
            sb.toString()
        }.getOrElse { sb.toString() + "\n(dump failed: ${it.message})" }
    }

    // ---- custom keys ----
    private fun parseCustom(t: String): Custom? {
        val keys = mutableListOf<CKey>(); var session: Int? = null; var burst = 1; var range: Range<Int>? = null; var preview = true
        for (raw in t.lines()) {
            val ln = raw.trim(); if (ln.isEmpty() || ln.startsWith("#")) continue
            val eq = ln.indexOf('='); if (eq < 1) continue
            val k = ln.substring(0, eq).trim(); var v = ln.substring(eq + 1).trim()
            if (k.startsWith("@")) {
                when (k) {
                    "@session" -> session = runCatching { java.lang.Long.decode(v).toInt() }.getOrNull()
                    "@burst" -> burst = v.toIntOrNull()?.coerceIn(1, 16) ?: 1
                    "@range" -> v.split("-").mapNotNull { it.trim().toIntOrNull() }.let { if (it.size == 2) range = Range(it[0], it[1]) }
                    "@preview" -> preview = v != "0"
                }
                continue
            }
            var hint = 'i'
            if (v.length > 2 && v[1] == ':' && v[0] in "ibfl") { hint = v[0]; v = v.substring(2) }
            val nums = v.split(",").mapNotNull { x -> x.trim().let { s -> if (s.startsWith("0x")) runCatching { java.lang.Long.decode(s).toDouble() }.getOrNull() else s.toDoubleOrNull() } }
            if (nums.isNotEmpty()) keys += CKey(k, hint, nums.toDoubleArray())
        }
        return if (keys.isEmpty() && session == null && range == null && burst == 1) null else Custom(keys, session, burst, range, preview)
    }

    private fun cands(hint: Char, n: DoubleArray): List<Pair<Class<*>, Any>> {
        val out = mutableListOf<Pair<Class<*>, Any>>()
        val ia = IntArray(n.size) { n[it].toInt() }; val ba = ByteArray(n.size) { n[it].toInt().toByte() }
        val la = LongArray(n.size) { n[it].toLong() }; val fa = FloatArray(n.size) { n[it].toFloat() }
        val one = n.size == 1
        fun ints() { out += IntArray::class.java to ia; if (one) out += Int::class.javaObjectType to ia[0] }
        fun bytes() { out += ByteArray::class.java to ba; if (one) out += Byte::class.javaObjectType to ba[0] }
        fun longs() { out += LongArray::class.java to la; if (one) out += Long::class.javaObjectType to la[0] }
        fun floats() { out += FloatArray::class.java to fa; if (one) out += Float::class.javaObjectType to fa[0] }
        when (hint) { 'b' -> { bytes(); ints() }; 'l' -> { longs(); ints() }; 'f' -> floats(); else -> { ints(); bytes(); longs() } }
        return out
    }

    /** Vendor keys have a fixed native type; try the plausible Java types until the framework accepts one. */
    private fun setVendor(b: CaptureRequest.Builder, name: String, hint: Char, n: DoubleArray): Boolean {
        for ((cls, v) in cands(hint, n)) {
            @Suppress("UNCHECKED_CAST")
            val ok = runCatching { b.set(CaptureRequest.Key(name, cls as Class<Any>), v) }.isSuccess
            if (ok) { DebugLog.w("TEST vendor $name = ${n.contentToString()} accepted as ${cls.simpleName}"); return true }
        }
        DebugLog.w("TEST vendor $name REJECTED for every Java type"); return false
    }

    private fun rangeFor(l: Lens, j: Job, st: Step): Range<Int>? = when (st.m) {
        TMethod.LISTED -> listedRange(l, j.fps) ?: Range(j.fps, j.fps)
        TMethod.HIGHSPEED -> hsRange(l, j.size, j.fps) ?: Range(j.fps, j.fps)
        TMethod.SMVR -> when (smvrVariants(l, j.size, j.fps, true)[st.v].range) { 0 -> Range(j.fps, j.fps); 1 -> Range(30, 30); else -> null }
        TMethod.CUSTOM -> j.custom?.range ?: Range(j.fps, j.fps)
        else -> Range(j.fps, j.fps)
    }

    /** Frame-rate range + vendor keys; used for both the session parameters and every capture request. */
    private fun fillRequest(b: CaptureRequest.Builder, l: Lens, j: Job, st: Step, session: Boolean) {
        rangeFor(l, j, st)?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        fun put(name: String, hint: Char, vararg n: Double) { if (!session || isSessionKey(l, name)) setVendor(b, name, hint, n) }
        when (st.m) {
            TMethod.SMVR -> put(SMVR_KEY, 'i', smvrVariants(l, j.size, j.fps, true)[st.v].value.toDouble())
            TMethod.HFPS -> put(HFPS_KEY, 'i', if (st.v == 0) 1.0 else 2.0)
            TMethod.CUSTOM -> j.custom?.keys?.forEach { put(it.name, it.hint, *it.n) }
            else -> {}
        }
    }

    // ---- control ----
    fun start(l: Lens, sz: Size, fps: Int, m: TMethod, orient: Int, eis: Boolean, dr: Long = STD) {
        if (active) return
        active = true
        h.post {
            val st = steps(l, sz, fps, m, dr)
            if (st.isEmpty()) { endNow("${m.label} can't do ${sz.height}p $fps ${drName(dr)} on this lens: " + (if (m == TMethod.AUTO) (order.mapNotNull { why(l, sz, fps, it, dr) }.firstOrNull() ?: "nothing to try") else why(l, sz, fps, m, dr) ?: "not applicable")); return@post }
            val audio = fps <= 60 && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val custom = if (m == TMethod.CUSTOM) parseCustom(customText) else null
            job = Job(l, sz, fps, st, orient, audio, eis, dr, custom)
            if (infoLogged.add(l.logicalId)) DebugLog.w("TEST camera info\n" + describe(l))
            DebugLog.w("TEST start lens=${l.logicalId} ${sz.width}x${sz.height} fps=$fps ${drName(dr)} steps=${st.map { it.label }} audio=$audio eis=$eis")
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

    // ---- one attempt = one step ----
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
        val st = j.steps[j.idx]; val m = st.m; val my = ++gen
        killAttempt(true); committed = false; loggedRes = false; dbgN = 0
        val l = j.lens; val sz = j.size
        val proving = m == TMethod.SMVR && j.proven != j.idx
        say((if (proving) "Probing " else "Trying ") + "${st.label}: ${sz.height}p ${j.fps} fps ${if (j.ten) drName(j.dr) else ""}…")
        val sv = if (m == TMethod.SMVR) smvrVariants(l, sz, j.fps, true)[st.v] else null
        try {
            val u = Storage.newVideo(ctx, "_TEST_${sz.height}p${j.fps}${if (j.ten) "_10bit" else ""}_${m.label.replace("-", "")}"); uri = u
            val p = ctx.contentResolver.openFileDescriptor(u, "rw")!!; pfd = p
            val mr = MediaRecorder(); rec = mr
            val audioNow = j.audio && m != TMethod.SMVR
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (audioNow) mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4); mr.setOutputFile(p.fileDescriptor)
            mr.setVideoEncoder(if (j.hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            if (j.ten) mr.setVideoEncodingProfileLevel(if (j.dr == HDR10) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 else if (j.dr == HDR10P) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51)
            if (audioNow) { mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); mr.setAudioEncodingBitRate(128000); mr.setAudioSamplingRate(44100) }
            mr.setVideoSize(sz.width, sz.height); mr.setVideoFrameRate(sv?.recFps ?: j.fps); mr.setVideoEncodingBitRate(bitrate(sz, j.fps))
            val so = chars(l).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            mr.setOrientationHint((so - j.orient + 360) % 360)
            mr.prepare()
        } catch (e: Exception) { DebugLog.w("TEST prepare failed: ${e.message}"); codecOrNext("encoder refused ${if (j.hevc) "HEVC" else "H.264"}: ${e.message}"); return }
        val usePreview = m != TMethod.SOLO && j.custom?.preview != false
        val pv = previewFor(l, sz, m, j.fps)
        val surfaces = mutableListOf<Surface>()
        if (usePreview) {
            val stx = tv.surfaceTexture ?: run { endNow("No preview surface"); return }
            stx.setDefaultBufferSize(pv.width, pv.height); onPreview(pv)
            val sf = Surface(stx); surf = sf; surfaces += sf
        } else onPreview(pv)
        surfaces += rec!!.surface
        val outs = surfaces.map { OutputConfiguration(it).also { oc -> if (j.ten && Build.VERSION.SDK_INT >= 33) oc.dynamicRangeProfile = j.dr } }
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (my != gen) { s.close(); return }
                sess = s
                try { request(s, j, st, my) } catch (e: Exception) { DebugLog.w("TEST request failed: ${e.message}"); next("request refused: ${e.message}"); return }
                startRec(j, my, proving)
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { if (my == gen) next("session configuration rejected") }
        }
        try {
            val customType = j.custom?.session
            val type = when { m == TMethod.HIGHSPEED -> SessionConfiguration.SESSION_HIGH_SPEED; m == TMethod.CUSTOM && customType != null -> customType; else -> SessionConfiguration.SESSION_REGULAR }
            val sc = SessionConfiguration(type, outs, exec, cb)
            if (m == TMethod.SMVR || m == TMethod.HFPS || m == TMethod.CUSTOM) runCatching {
                val sb = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD); fillRequest(sb, l, j, st, true); sc.sessionParameters = sb.build()
            }.onFailure { DebugLog.w("TEST session params failed: ${it.message}") }
            DebugLog.w("TEST session type=$type outputs=${outs.size} step=${st.label}")
            d.createCaptureSession(sc)
        } catch (e: Exception) { DebugLog.w("TEST session failed: ${e.message}"); next("can't configure: ${e.message}") }
    }

    private fun burstFor(l: Lens, j: Job, st: Step): Int = when (st.m) {
        TMethod.SMVR -> { val sv = smvrVariants(l, j.size, j.fps, true)[st.v]; if (sv.burst) smvrBatch(l, j.size, j.fps) ?: 1 else 1 }
        TMethod.CUSTOM -> j.custom?.burst ?: 1
        else -> 1
    }

    private fun request(s: CameraCaptureSession, j: Job, st: Step, my: Int) {
        val d = dev ?: return; val l = j.lens; val c = chars(l); val m = st.m
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        surf?.let { b.addTarget(it) }; b.addTarget(rec!!.surface)
        fillRequest(b, l, j, st, false)
        // EIS is the usual silent killer of high frame rates, so it's off unless asked for
        val eisOk = j.eis && m != TMethod.HIGHSPEED && m != TMethod.SMVR && c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(1) == true
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (eisOk) 1 else 0)
        if (m == TMethod.SCENE) { b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE); b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_HIGH_SPEED_VIDEO) }
        if (m == TMethod.MANUAL) {
            val fd = 1_000_000_000L / j.fps
            val ex = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { (fd / 2).coerceIn(it.lower, it.upper) } ?: (fd / 2)
            val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { 800.coerceIn(it.lower, it.upper) } ?: 800
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, fd); b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ex); b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }
        if (m != TMethod.HIGHSPEED) {
            if (c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            b.set(CaptureRequest.SCALER_CROP_REGION, crop(l, j.size))
        }
        val req = b.build()
        val n = burstFor(l, j, st)
        DebugLog.w("TEST request step=${st.label} range=${rangeFor(l, j, st)} burst=$n")
        if (m == TMethod.HIGHSPEED) {
            val hs = s as CameraConstrainedHighSpeedCaptureSession
            hs.setRepeatingBurst(hs.createHighSpeedRequestList(req), statCb(my), h)
        } else if (n > 1) s.setRepeatingBurst(List(n) { req }, statCb(my), h)
        else s.setRepeatingRequest(req, statCb(my), h)
    }

    private fun startRec(j: Job, my: Int, proving: Boolean) {
        try { rec!!.start(); recStarted = true; recT0 = SystemClock.elapsedRealtime() } catch (e: Exception) { DebugLog.w("TEST rec start failed: ${e.message}"); codecOrNext("encoder failed to start: ${e.message}"); return }
        winFn = -1L; winCnt = 0
        if (proving) h.postDelayed({ probe(my) }, 3200)
        else if (j.steps[j.idx].m == TMethod.SMVR) { committed = true; say("✔ ${j.steps[j.idx].label} proven. Recording…"); onState(true) }
        else h.postDelayed({ if (my == gen && !committed) next("no frames or far too slow") }, 4500)
    }

    /** SMVR is batched, so result rates prove nothing. Record ~3 s, stop, and count the frames in the file against real time. */
    private fun probe(my: Int) {
        if (my != gen) return
        val j = job ?: return; val st = j.steps[j.idx]; val u = uri ?: return
        val wall = (SystemClock.elapsedRealtime() - recT0) / 1000f
        var okStop = true
        runCatching { sess?.stopRepeating(); sess?.abortCaptures() }
        try { rec?.stop() } catch (e: Exception) { okStop = false; DebugLog.w("TEST probe stop: ${e.message}") }
        recStarted = false
        val a = if (okStop) analyze(u) else null
        if (a == null) { next("no frames were saved"); return }
        val cap = a.n / wall
        DebugLog.w("TEST probe ${st.label}: ${a.n} frames in ${"%.2f".format(wall)} s real time = ${"%.1f".format(cap)} fps captured; file timeline ${"%.1f".format(a.timeline)} fps")
        if (cap >= j.fps * 0.75f) { j.proven = j.idx; attempt() }
        else next("only ${"%.1f".format(cap)} fps captured in real time (${a.n} frames / ${"%.1f".format(wall)} s; file timeline ${"%.1f".format(a.timeline)} fps)")
    }

    /** Measures real fps from frame numbers + sensor timestamps; the first 1 s window decides whether a normal method is kept. */
    private fun statCb(my: Int) = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            if (my != gen || !recStarted) return
            val j = job ?: return
            val st = j.steps[j.idx]
            val fn = res.frameNumber; val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            if (!loggedRes) {
                loggedRes = true
                val rx = Regex("smvr|hfr|fps|speed|batch|slow|rate|frame", RegexOption.IGNORE_CASE)
                val vk = res.keys.filter { !it.name.startsWith("android.") && rx.containsMatchIn(it.name) }.joinToString("; ") { it.name + "=" + runCatching { fmtVal(res.get(it)) }.getOrDefault("?") }
                DebugLog.w("TEST first result: aeRange=${res.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)} frameDuration=${res.get(CaptureResult.SENSOR_FRAME_DURATION)} vendor[$vk]")
            }
            if (dbgN < 8) { dbgN++; DebugLog.w("TEST result #$dbgN frame=$fn dt=${if (lastTs > 0) "%.1f".format((ts - lastTs) / 1e6) else "-"} ms") }
            lastTs = ts; winCnt++
            if (winFn < 0) { winFn = fn; winTs = ts; winCnt = 0; return }
            val dt = ts - winTs
            if (dt < 1_000_000_000L) return
            val fps = (fn - winFn) * 1e9f / dt
            val rps = winCnt * 1e9f / dt
            winFn = fn; winTs = ts; winCnt = 0
            DebugLog.w("TEST ${st.label}: frames/s=${"%.1f".format(fps)} results/s=${"%.1f".format(rps)} (want ${j.fps})")
            if (st.m == TMethod.SMVR) { if (committed) onFps(fps, st.label); return }   // judged from the file, not from results
            if (committed) { onFps(fps, st.label); return }
            if (fps >= j.fps * 0.88f && fps <= j.fps * 1.15f) {
                committed = true
                say("✔ ${st.label} works: ${"%.1f".format(fps)} fps measured. Recording…")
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
        val st = j.steps[j.idx]
        j.notes += "${st.label}: $reason"; DebugLog.w("TEST ${st.label} failed: $reason")
        j.idx++; j.flipped = j.ten; j.hevc = j.hevc0
        if (j.idx < j.steps.size) attempt()
        else endNow("No method reached ${j.fps} fps on this lens. " + j.notes.joinToString("; ") + ". Tap 'Copy report' and send it to Claude.")
    }

    // ---- finishing ----
    private fun analyze(u: Uri): Ana? {
        val ex = MediaExtractor(); var p: ParcelFileDescriptor? = null
        return try {
            p = ctx.contentResolver.openFileDescriptor(u, "r") ?: return null
            ex.setDataSource(p.fileDescriptor)
            val ti = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video") == true } ?: return null
            ex.selectTrack(ti)
            var n = 0; var first = -1L; var last = 0L
            while (true) { val t = ex.sampleTime; if (t < 0) break; if (first < 0) first = t; last = t; n++; if (!ex.advance()) break }
            if (n == 0) null else Ana(n, first, last)
        } catch (e: Exception) { DebugLog.w("TEST analyze failed: ${e.message}"); null } finally { runCatching { ex.release() }; runCatching { p?.close() } }
    }

    private fun saveAndEnd() {
        val u = uri; val j = job; var ok = true
        val st = j?.steps?.getOrNull(j.idx)
        val wall = (SystemClock.elapsedRealtime() - recT0) / 1000f
        runCatching { sess?.stopRepeating(); sess?.abortCaptures() }
        if (recStarted) try { rec?.stop() } catch (e: Exception) { ok = false; DebugLog.w("TEST stop failed: ${e.message}") }
        recStarted = false; committed = false
        if (ok && u != null && j != null && st != null) {
            Storage.done(ctx, u); uri = null; onSaved(u)
            val batch = if (st.m == TMethod.SMVR) smvrBatch(j.lens, j.size, j.fps) else null
            verify(u, st.label, j.size, j.fps, wall, batch, j.ten)
        }
        endNow(if (ok) null else "Recording too short to save")
    }

    /** Proves what was really saved: frames per real second, the file's own timeline, bit depth; then optionally re-stamps slow motion to real time. */
    private fun verify(u: Uri, label: String, sz: Size, fps: Int, wall: Float, batch: Int?, ten: Boolean) = Thread {
        try {
            val a = analyze(u)
            if (a == null) { say("Saved ✔ ($label), but couldn't read it back"); return@Thread }
            val cap = a.n / wall; val tl = a.timeline
            val depth = fileDepth(u)
            DebugLog.w("TEST saved $label: ${a.n} frames, wall ${"%.2f".format(wall)} s, captured ${"%.1f".format(cap)} fps, timeline ${"%.1f".format(tl)} fps$depth")
            val ratio = if (tl > 0) cap / tl else 1f
            say("Saved ✔ ${sz.width}x${sz.height} ($label): captured ${"%.0f".format(cap)} fps real-time · file plays at ${"%.0f".format(tl)} fps" + (if (ratio > 1.6f) " (slow motion ×${"%.1f".format(ratio)})" else "") + depth)
            val factor = batch ?: Math.round(ratio)
            if (retime && factor >= 2 && cap >= fps * 0.6f && tl > 0) {
                val rt = retime(u, factor, fps)
                if (rt != null) { onSaved(rt); say("✔ Real-time copy saved: ${sz.height}p ${fps} fps plays at normal speed (frames captured ${"%.0f".format(cap)}/s, timestamps ÷$factor)") }
                else say("Couldn't write the real-time copy (see log)")
            }
        } catch (e: Exception) { DebugLog.w("TEST verify failed: ${e.message}"); say("Saved ✔ ($label)") }
    }.start()

    /** Re-stamps a slow-motion file so it plays in real time (no re-encoding): every timestamp is divided by [factor]. */
    private fun retime(u: Uri, factor: Int, fps: Int): Uri? {
        val ex = MediaExtractor(); var pin: ParcelFileDescriptor? = null; var out: Uri? = null; var pout: ParcelFileDescriptor? = null; var mux: MediaMuxer? = null
        var started = false
        return try {
            pin = ctx.contentResolver.openFileDescriptor(u, "r") ?: return null
            ex.setDataSource(pin.fileDescriptor)
            val ti = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video") == true } ?: return null
            val fmt = ex.getTrackFormat(ti); ex.selectTrack(ti)
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            out = Storage.newVideo(ctx, "_TEST_REALTIME_${fps}fps")
            pout = ctx.contentResolver.openFileDescriptor(out, "rw") ?: return null
            mux = MediaMuxer(pout.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (fmt.containsKey(MediaFormat.KEY_ROTATION)) mux.setOrientationHint(fmt.getInteger(MediaFormat.KEY_ROTATION))
            val tr = mux.addTrack(fmt); mux.start(); started = true
            val buf = ByteBuffer.allocate(8 * 1024 * 1024); val info = MediaCodec.BufferInfo(); var first = -1L
            while (true) {
                buf.clear(); val n = ex.readSampleData(buf, 0); if (n < 0) break
                val t = ex.sampleTime; if (first < 0) first = t
                info.set(0, n, (t - first) / factor, ex.sampleFlags)
                mux.writeSampleData(tr, buf, info); if (!ex.advance()) break
            }
            mux.stop(); started = false; Storage.done(ctx, out); out
        } catch (e: Exception) {
            DebugLog.w("TEST retime failed: ${e.message}")
            out?.let { runCatching { ctx.contentResolver.delete(it, null, null) } }; null
        } finally { if (started) runCatching { mux?.stop() }; runCatching { mux?.release() }; runCatching { ex.release() }; runCatching { pin?.close() }; runCatching { pout?.close() } }
    }

    /** Reads the saved file's real encoder profile and colour tag, so "10-bit" is proven and not assumed. */
    private fun fileDepth(u: Uri): String {
        val ex = MediaExtractor(); var p: ParcelFileDescriptor? = null
        return try {
            p = ctx.contentResolver.openFileDescriptor(u, "r") ?: return ""
            ex.setDataSource(p.fileDescriptor)
            val f = (0 until ex.trackCount).map { ex.getTrackFormat(it) }.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video") == true } ?: return ""
            val prof = if (f.containsKey(MediaFormat.KEY_PROFILE)) f.getInteger(MediaFormat.KEY_PROFILE) else -1
            val tr = if (f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) f.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val ten = prof == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 || prof == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 || prof == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            val trName = when (tr) { MediaFormat.COLOR_TRANSFER_HLG -> "HLG"; MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ/HDR10"; -1 -> "no colour tag"; else -> "SDR" }
            DebugLog.w("TEST file profile=$prof transfer=$tr")
            " · ${if (ten) "10-bit" else "8-bit"} · $trName"
        } catch (e: Exception) { "" } finally { runCatching { ex.release() }; runCatching { p?.close() } }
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
