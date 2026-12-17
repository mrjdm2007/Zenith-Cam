package com.zenith.camera

import android.Manifest
import android.animation.LayoutTransition
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.*
import android.widget.*
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val bg = Color.parseColor("#0B0B0D"); private val accent = Color.parseColor("#FFB300"); private val txt = Color.parseColor("#EDEDED"); private val dim = Color.parseColor("#9A9AA0"); private val red = Color.parseColor("#E53935")
    private val M = ViewGroup.LayoutParams.MATCH_PARENT; private val W = ViewGroup.LayoutParams.WRAP_CONTENT
    private lateinit var tv: TextureView; private lateinit var engine: CameraEngine
    private lateinit var stage: FrameLayout; private lateinit var grid: GridView; private lateinit var ring: View; private lateinit var flash: View; private lateinit var zoomToast: TextView
    private lateinit var seek: SeekBar; private lateinit var zoomLabel: TextView
    private lateinit var ratioBtn: TextView; private lateinit var resBtn: TextView; private lateinit var fpsBtn: TextView; private lateinit var proBtn: TextView; private lateinit var gridBtn: ImageView
    private lateinit var stabBtn: TextView; private lateinit var afBtn: TextView; private lateinit var aBtn: TextView; private lateinit var bBtn: TextView; private lateinit var rackBtn: TextView
    private lateinit var pro: LinearLayout; private lateinit var lensRow: LinearLayout; private lateinit var focusRow: LinearLayout; private lateinit var focusSeek: SeekBar; private lateinit var focusLabel: TextView
    private lateinit var adj: SeekBar; private lateinit var adjLabel: TextView
    private lateinit var hdrBtn: TextView; private lateinit var manualPane: LinearLayout; private lateinit var lookPane: LinearLayout
    private lateinit var sInt: SeekBar; private lateinit var sR: SeekBar; private lateinit var sG: SeekBar; private lateinit var sB: SeekBar
    private val presetChips = mutableListOf<TextView>(); private var lookP = Looks.Params(); private var hdrOn = false
    private lateinit var adjBox: LinearLayout; private lateinit var chipScroll: HorizontalScrollView; private lateinit var expBtn: TextView; private lateinit var flipView: View; private lateinit var settingsPane: LinearLayout
    private val lookLabels = mutableMapOf<String, TextView>(); private var restored = false; private var uiRot = 0; private var zoomAnim: ValueAnimator? = null
    private lateinit var flashBtn: TextView; private lateinit var timerBtn: TextView; private lateinit var nightBtn: TextView; private lateinit var edge: View; private lateinit var meter: View; private lateinit var countdown: TextView
    private lateinit var pullRow: LinearLayout; private var timerSecs = 0; private var flashIdx = 0; private var pullA = -1; private var pullB = -1; private var counting = false
    private val meterTick = object : Runnable { override fun run() { meter.scaleY = (engine.audioLevel() / 32767f).coerceIn(0.02f, 1f); ui.postDelayed(this, 90) } }
    private val chips = mutableListOf<TextView>()
    private lateinit var shutter: View; private lateinit var thumb: ImageView; private lateinit var timer: TextView
    private lateinit var photoTab: TextView; private lateinit var videoTab: TextView
    private lateinit var orient: OrientationEventListener
    private val ui = Handler(Looper.getMainLooper())
    private val pills = mutableListOf<Pair<TextView, Float>>()
    private var isFront = false; private var activeLens: Lens? = null; private var video = false; private var vertical = true
    private var minZ = 1f; private var maxZ = 1f; private var curZoom = 1f; private var ratioIdx = 0; private var resIdx = 0; private var uhd = false
    private var secs = 0; private var lastUri: Uri? = null; private var lastIsVideo = false
    private var sel = 0; private val adjProg = intArrayOf(0, 0, 0, 0); private var mf = false; private var fa = -1; private var fb = -1
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun oval(c: String) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor(c)) }
    private fun pillBg(c: String, r: Int = 16) = GradientDrawable().apply { cornerRadius = dp(r).toFloat(); setColor(Color.parseColor(c)) }
    private val tick = object : Runnable { override fun run() { secs++; timer.text = "●  %02d:%02d".format(secs / 60, secs % 60); ui.postDelayed(this, 1000) } }
    private val wbNames = mapOf(1 to "Auto", 5 to "Daylight", 6 to "Cloudy", 2 to "Tungsten", 3 to "Fluor.", 8 to "Shade")
    private val ratioNames = listOf("4:3", "16:9", "16:10"); private val gridNames = listOf("Off", "3×3", "φ", "Spiral")

    // ---- CLAUDE TESTING state ----
    private lateinit var lab: TestLab; private lateinit var testBox: ScrollView; private lateinit var testHint: TextView; private lateinit var testStatus: TextView; private lateinit var customEdit: EditText
    private var tLens: Lens? = null; private var tH = 1080; private var tFps = 30; private var tMethod = TMethod.AUTO; private var tDr = TestLab.STD
    private var tOn = false; private var tEis = false; private var lastToast: Toast? = null
    private fun isRec() = engine.recording || lab.active

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Prefs.init(this); DebugLog.init(this)
        tv = TextureView(this)
        engine = CameraEngine(this, tv) { m -> DebugLog.w(m); runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() } }
        lab = TestLab(this, getSystemService(android.hardware.camera2.CameraManager::class.java), tv) { m -> testSay(m) }
        minZ = engine.back.firstOrNull()?.ratio ?: 1f
        maxZ = ((engine.back.lastOrNull()?.ratio ?: 1f) * 4f).coerceIn(2f, 10f)
        adjProg[0] = -engine.evRange.lower
        buildUi()
        engine.onPreview = { s: Size -> runOnUiThread { val w = resources.displayMetrics.widthPixels; stage.layoutParams = FrameLayout.LayoutParams(w, w * s.width / s.height, Gravity.TOP).apply { topMargin = dp(52) } } }
        engine.onSaved = { u, v -> lastUri = u; lastIsVideo = v; loadThumb(u) }
        lab.onPreview = { s: Size -> engine.onPreview(s) }
        lab.onState = { r -> runOnUiThread { recUi(r) } }
        lab.onSaved = { u -> lastUri = u; lastIsVideo = true; loadThumb(u) }
        lab.onFps = { f, m -> runOnUiThread { testStatus.text = "Recording via $m: %.1f fps measured".format(f) } }
        lab.onEnd = { runOnUiThread { resumeCamera() } }
        engine.onRecording = { r -> runOnUiThread { recUi(r) } }
        engine.onSession = { runOnUiThread { updateResLabel(); refreshAdj(); updateStab(); restoreOnce() } }
        engine.onReadout = { iso, ns, fd -> runOnUiThread { readout(iso, ns, fd) } }
        orient = object : OrientationEventListener(this) {
            override fun onOrientationChanged(d: Int) {
                if (d == ORIENTATION_UNKNOWN) return
                val o = ((d + 45) / 90 * 90) % 360; engine.orientation = o
                if (o != uiRot) { uiRot = o; runOnUiThread { rotateUi(o) } }
                val v = o == 0 || o == 180
                if (v != vertical) { vertical = v; engine.setVertical(v); runOnUiThread { updateVertical() } }
            }
        }
        ratioIdx = Prefs.int("ratio", 0); engine.setRatio(ratioIdx); ratioBtn.text = ratioNames[ratioIdx]
        uhd = Prefs.int("uhd", 0) == 1; engine.setUhd(uhd)
        grid.style = Prefs.int("grid", 0); tintGrid()
        adjProg[3] = Prefs.int("wb", 0); engine.setWb(adjProg[3]); engine.setStab(Prefs.int("stab", -1))
        hdrOn = Prefs.int("hdr", 0) == 1; engine.hdr = hdrOn; hdrBtn.setTextColor(if (hdrOn) accent else txt)
        adjProg[0] = Prefs.int("adj0", -engine.evRange.lower); adjProg[1] = Prefs.int("adj1", 0); adjProg[2] = Prefs.int("adj2", 0)
        engine.jpegQ = Prefs.int("jq", 95); engine.previewMax = if (Prefs.int("pv", 720) == 1080) 1920 else 1280
        engine.antiband = Prefs.int("ab", 3); timerSecs = Prefs.int("timer", 0); timerBtn.text = if (timerSecs == 0) "⏱" else "${timerSecs}s"; timerBtn.setTextColor(if (timerSecs == 0) txt else accent)
        resIdx = Prefs.int("res", 0); engine.setRes(resIdx)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = resumeCamera()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
    }

    private fun recUi(r: Boolean) { setShutter(r); edge.visibility = if (r) View.VISIBLE else View.GONE; meter.visibility = if (r) View.VISIBLE else View.GONE; if (r) ui.post(meterTick) else ui.removeCallbacks(meterTick); if (r) { secs = 0; timer.text = "●  00:00"; timer.visibility = View.VISIBLE; ui.postDelayed(tick, 1000) } else { ui.removeCallbacks(tick); timer.visibility = View.GONE } }

    private fun chip(t: String) = TextView(this).apply { text = t; textSize = 12f; setTextColor(txt); gravity = Gravity.CENTER; setPadding(dp(8), dp(6), dp(8), dp(6)); background = pillBg("#1E1E22"); layoutParams = LinearLayout.LayoutParams(W, W).apply { setMargins(dp(3), 0, dp(3), 0) } }
    private fun roundBtn(t: String, size: Int = 40, sz: Float = 12f) = TextView(this).apply { text = t; textSize = sz; setTextColor(txt); gravity = Gravity.CENTER; background = oval("#26262B"); layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(5), 0, dp(5), 0) } }
    private fun icon(res: Int, size: Int) = ImageView(this).apply { setImageResource(res); setColorFilter(txt); setPadding(dp(size / 4), dp(size / 4), dp(size / 4), dp(size / 4)) }
    private fun slot(v: View, size: Int) = FrameLayout(this).apply { addView(v, FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER)); layoutParams = LinearLayout.LayoutParams(0, W, 1f) }
    private fun styled(s: SeekBar, l: SeekBar.OnSeekBarChangeListener) = s.apply { progressTintList = android.content.res.ColorStateList.valueOf(accent); thumbTintList = progressTintList; setOnSeekBarChangeListener(l) }
    private fun listener(f: (Int, Boolean) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) = f(p, u)
        override fun onStartTrackingTouch(s: SeekBar) {}; override fun onStopTrackingTouch(s: SeekBar) {}
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(bg); fitsSystemWindows = true }
        stage = FrameLayout(this); grid = GridView(this)
        ring = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0); setStroke(dp(2), accent) }; alpha = 0f }
        flash = View(this).apply { setBackgroundColor(Color.WHITE); alpha = 0f }
        zoomToast = TextView(this).apply { setTextColor(accent); textSize = 22f; setTypeface(typeface, Typeface.BOLD); alpha = 0f }
        stage.addView(tv, FrameLayout.LayoutParams(M, M)); stage.addView(grid, FrameLayout.LayoutParams(M, M)); stage.addView(flash, FrameLayout.LayoutParams(M, M))
        stage.addView(ring, FrameLayout.LayoutParams(dp(64), dp(64))); stage.addView(zoomToast, FrameLayout.LayoutParams(W, W, Gravity.CENTER))
        edge = View(this).apply { background = GradientDrawable().apply { setColor(0); setStroke(dp(3), red) }; visibility = View.GONE }   // thin red edge while recording
        meter = View(this).apply { setBackgroundColor(Color.parseColor("#88FFFFFF")); visibility = View.GONE; pivotY = dp(120).toFloat() }   // mic level
        countdown = TextView(this).apply { setTextColor(Color.WHITE); textSize = 96f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER; visibility = View.GONE }
        stage.addView(edge, FrameLayout.LayoutParams(M, M)); stage.addView(meter, FrameLayout.LayoutParams(dp(4), dp(120), Gravity.BOTTOM or Gravity.START).apply { leftMargin = dp(8); bottomMargin = dp(14) })
        stage.addView(countdown, FrameLayout.LayoutParams(W, W, Gravity.CENTER))
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { applyZoom(curZoom * d.scaleFactor); flashZoom(); return true }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (mf) return true
                engine.tap(if (isFront) 1 - e.x / stage.width else e.x / stage.width, e.y / stage.height)
                ring.x = e.x - dp(32); ring.y = e.y - dp(32); ring.animate().cancel(); ring.alpha = 1f; ring.animate().alpha(0f).setStartDelay(700).setDuration(300).start(); return true
            }
        })
        stage.setOnTouchListener { _, e -> pinch.onTouchEvent(e); if (!pinch.isInProgress) taps.onTouchEvent(e); true }
        val sw = resources.displayMetrics.widthPixels
        root.addView(stage, FrameLayout.LayoutParams(sw, sw * 16 / 9, Gravity.TOP).apply { topMargin = dp(52) })

        // top bar
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), 0, dp(10), 0) }
        top.addView(TextView(this).apply { text = "ZENITH"; setTextColor(txt); textSize = 14f; letterSpacing = 0.3f; setTypeface(typeface, Typeface.BOLD) }, LinearLayout.LayoutParams(0, W, 1f))
        ratioBtn = chip("4:3").apply { setOnClickListener { if (!isRec()) { ratioIdx = (ratioIdx + 1) % 3; text = ratioNames[ratioIdx]; Prefs.put("ratio", ratioIdx); resIdx = 0; engine.setRatio(ratioIdx) } } }
        resBtn = chip("MP").apply { setOnClickListener { onRes() } }
        fpsBtn = chip("30").apply { visibility = View.GONE; setOnClickListener { toggleFps() } }
        gridBtn = icon(R.drawable.ic_grid, 36).apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)); setOnClickListener { grid.style = (grid.style + 1) % 4; Prefs.put("grid", grid.style); tintGrid(); updateVertical() } }
        proBtn = chip("PRO").apply { setOnClickListener { togglePro() } }
        hdrBtn = chip("HDR").apply { setOnClickListener { hdrOn = !hdrOn; engine.hdr = hdrOn; Prefs.put("hdr", if (hdrOn) 1 else 0); setTextColor(if (hdrOn) accent else txt) } }
        flashBtn = chip("⚡ off").apply { setOnClickListener { cycleFlash() } }
        listOf(ratioBtn, resBtn, fpsBtn, hdrBtn, flashBtn, gridBtn, proBtn).forEach { top.addView(it) }
        root.addView(top, FrameLayout.LayoutParams(M, dp(52), Gravity.TOP))
        timer = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(12), dp(4), dp(12), dp(4)); visibility = View.GONE; background = pillBg("#E53935") }
        root.addView(timer, FrameLayout.LayoutParams(W, W, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(62) })

        // pro drawer
        pro = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = View.GONE; setPadding(dp(14), dp(10), dp(14), dp(10)); background = pillBg("#EE141418", 20) }
        val zRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        zoomLabel = TextView(this).apply { setTextColor(accent); textSize = 12f; minWidth = dp(76) }
        seek = styled(SeekBar(this).apply { max = 1000 }, listener { p, u -> if (u) applyZoom(minZ * exp(p / 1000f * ln(maxZ / minZ))) })
        zRow.addView(zoomLabel); zRow.addView(seek, LinearLayout.LayoutParams(0, W, 1f))
        val chipRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(2)) }
        listOf("ISO", "SHUTTER", "WB", "EV").forEachIndexed { i, n -> val c = chip(n).apply { textSize = 11f; setOnClickListener { sel = intArrayOf(1, 2, 3, 0)[i]; updateChips(); refreshAdj() } }; chips += c; chipRow.addView(c) }
        val adjRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        adjLabel = TextView(this).apply { setTextColor(txt); textSize = 12f; minWidth = dp(76) }
        adj = styled(SeekBar(this), listener { p, u -> if (u) onAdj(p) })
        adjRow.addView(adjLabel); adjRow.addView(adj, LinearLayout.LayoutParams(0, W, 1f))
        val row2 = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) }
        stabBtn = roundBtn("—", 40, 9f).apply { setOnClickListener { cycleStab() } }
        afBtn = roundBtn("AF").apply { setOnClickListener { toggleMf() } }
        aBtn = roundBtn("A").apply { visibility = View.GONE; setOnClickListener { fa = focusSeek.progress; setTextColor(accent) } }
        bBtn = roundBtn("B").apply { visibility = View.GONE; setOnClickListener { fb = focusSeek.progress; setTextColor(accent) } }
        rackBtn = roundBtn("Rack", 40, 10f).apply { visibility = View.GONE; setOnClickListener { rack() } }
        listOf(stabBtn, afBtn, aBtn, bBtn, rackBtn).forEach { row2.addView(it) }
        val row3 = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) }
        timerBtn = roundBtn("⏱", 40, 13f).apply { setOnClickListener { timerSecs = when (timerSecs) { 0 -> 3; 3 -> 10; else -> 0 }; Prefs.put("timer", timerSecs); text = if (timerSecs == 0) "⏱" else "${timerSecs}s"; setTextColor(if (timerSecs == 0) txt else accent) } }
        nightBtn = roundBtn("🌙", 40, 13f).apply { setOnClickListener { val on = !engine.night; engine.setNightMode(on); setTextColor(if (on) accent else txt); alpha = if (on) 1f else 0.7f; toast(if (on) "Night photo: 1 s, ISO 1000 (use a tripod)" else "Night photo off") } }
        row3.addView(timerBtn); row3.addView(nightBtn)
        focusRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        focusLabel = TextView(this).apply { setTextColor(txt); textSize = 12f; minWidth = dp(76); text = "∞" }
        focusSeek = styled(SeekBar(this).apply { max = 1000 }, listener { p, u -> if (u) engine.setFocus(p / 1000f) })
        focusRow.addView(focusLabel); focusRow.addView(focusSeek, LinearLayout.LayoutParams(0, W, 1f))
        manualPane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listOf<View>(zRow, row2, row3, focusRow).forEach { manualPane.addView(it) }
        lookPane = buildLookPane()
        val tabRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(6)) }
        val tabM = chip("MANUAL").apply { setTextColor(accent) }; val tabL = chip("LOOK")
        tabM.setOnClickListener { manualPane.visibility = View.VISIBLE; lookPane.visibility = View.GONE; tabM.setTextColor(accent); tabL.setTextColor(txt) }
        tabL.setOnClickListener { manualPane.visibility = View.GONE; lookPane.visibility = View.VISIBLE; tabL.setTextColor(accent); tabM.setTextColor(txt) }
        tabRow.addView(tabM); tabRow.addView(tabL)
        settingsPane = buildSettingsPane(); val tabS = chip("SETTINGS")
        testBox = buildTestPane(); val tabT = chip("CLAUDE TESTING")
        val panes = listOf<View>(manualPane, lookPane, settingsPane, testBox); val tabs = listOf(tabM, tabL, tabS, tabT)
        tabs.forEachIndexed { i, t -> t.setOnClickListener { panes.forEachIndexed { j, p -> p.visibility = if (i == j) View.VISIBLE else View.GONE }; tabs.forEachIndexed { j, x -> x.setTextColor(if (i == j) accent else txt) } } }
        tabRow.addView(tabS); tabRow.addView(tabT); pro.layoutTransition = LayoutTransition()
        pro.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(tabRow) })
        pro.addView(manualPane); pro.addView(lookPane); pro.addView(settingsPane); pro.addView(testBox)

        // lens selector (floating pill)
        lensRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(dp(6), dp(5), dp(6), dp(5)); background = pillBg("#A6000000", 26) }
        (engine.back.map { it.ratio } + 1.4f).distinct().sorted().forEach { r -> val t = roundBtn("", 42, 13f).apply { setOnClickListener { animateZoom(r) } }; pills += t to r; lensRow.addView(t) }
        val modes = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(8)) }
        photoTab = TextView(this).apply { text = "PHOTO"; textSize = 13f; letterSpacing = 0.15f; setPadding(dp(18), dp(4), dp(18), dp(4)); setOnClickListener { setVideo(false) } }
        videoTab = TextView(this).apply { text = "VIDEO"; textSize = 13f; letterSpacing = 0.15f; setPadding(dp(18), dp(4), dp(18), dp(4)); setOnClickListener { setVideo(true) } }
        modes.addView(photoTab); modes.addView(videoTab)
        thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = pillBg("#26262B", 12); clipToOutline = true; outlineProvider = ViewOutlineProvider.BACKGROUND
            setOnClickListener { lastUri?.let { u -> try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, if (lastIsVideo) "video/mp4" else "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (_: Exception) {} } } }
        shutter = View(this).apply {
            setOnClickListener { if (Prefs.int("hap", 1) == 1) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onShutter() }
            setOnTouchListener { v, e -> when (e.action) { MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(80).start(); MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }; false }
        }
        val flip = icon(R.drawable.ic_flip, 52).apply { background = oval("#26262B"); setOnClickListener { flipCamera() } }
        flipView = flip
        val shutterRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        shutterRow.addView(slot(thumb, 52)); shutterRow.addView(slot(shutter, 74)); shutterRow.addView(slot(flip, 52))
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(24), dp(12), dp(14)); background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x000B0B0D, 0xF20B0B0D.toInt())) }
        bottom.addView(pro, LinearLayout.LayoutParams(M, W).apply { bottomMargin = dp(10) })
        // EXPOSURE: expands sideways in place of the lens selector, with real ISO / shutter / WB / EV values
        adjBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(dp(14), dp(6), dp(14), dp(6)); background = pillBg("#EE141418", 16) }
        adjBox.addView(adjRow, LinearLayout.LayoutParams(M, W))
        pullRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0) }   // A-to-B exposure pull (EV)
        listOf("Set A" to 0, "Set B" to 1, "Pull" to 2).forEach { (n, k) -> pullRow.addView(chip(n).apply { setOnClickListener { pullAction(k, this) } }) }
        adjBox.addView(pullRow, LinearLayout.LayoutParams(M, W))
        bottom.addView(adjBox, LinearLayout.LayoutParams(M, W).apply { bottomMargin = dp(8) })
        chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; visibility = View.GONE; addView(chipRow) }
        expBtn = chip("EXP").apply { setOnClickListener { toggleExp() } }
        val expBar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; layoutTransition = LayoutTransition() }
        expBar.addView(expBtn); expBar.addView(lensRow, LinearLayout.LayoutParams(W, W)); expBar.addView(chipScroll, LinearLayout.LayoutParams(0, W, 1f))
        bottom.addView(expBar, LinearLayout.LayoutParams(M, W)); bottom.layoutTransition = LayoutTransition()
        bottom.addView(modes); bottom.addView(shutterRow, LinearLayout.LayoutParams(M, W))
        root.addView(bottom, FrameLayout.LayoutParams(M, W, Gravity.BOTTOM))
        setContentView(root); setVideo(false); updateUi(1f); updateChips(); refreshAdj()
    }

    private fun tintGrid() { gridBtn.setColorFilter(if (grid.style == 0) dim else accent); Toast.makeText(this, "Grid: ${gridNames[grid.style]}", Toast.LENGTH_SHORT).show() }
    private fun togglePro() { val open = pro.visibility != View.VISIBLE; pro.visibility = if (open) View.VISIBLE else View.GONE; proBtn.setTextColor(if (open) accent else txt); if (!open) { sel = 0; updateChips(); refreshAdj() } }
    private fun flashZoom() { zoomToast.text = String.format("%.1fx", curZoom); zoomToast.animate().cancel(); zoomToast.alpha = 1f; zoomToast.animate().alpha(0f).setStartDelay(600).setDuration(300).start() }
    private fun onRes() {
        if (isRec()) return
        if (video) { uhd = !uhd; engine.setUhd(uhd); Prefs.put("uhd", if (uhd) 1 else 0); updateResLabel() }
        else { val n = engine.photoSizes().size; if (n > 1) { resIdx = (resIdx + 1) % n; engine.setRes(resIdx); Prefs.put("res", resIdx); updateResLabel() } }
    }

    // ---- exposure panel ----
    private fun fmtShut(ns: Long) = if (ns <= 0) "--" else if (ns >= 500_000_000) "%.1fs".format(ns / 1e9) else "1/%d".format((1e9 / ns).roundToInt())
    private fun isoFor(p: Int, l: Lens): Int { if (p == 0) return 0; val r = engine.isoRange(l) ?: return 0; return (r.lower * Math.pow(r.upper.toDouble() / r.lower, (p - 1) / 99.0)).toInt() }
    private fun shutFor(p: Int, l: Lens): Long {
        if (p == 0) return 0; val r = engine.shutRange(l) ?: return 0
        val hi = minOf(r.upper, if (video) 1_000_000_000L / engine.wantFps else 250_000_000L)
        return (r.lower * Math.pow(hi.toDouble() / r.lower, (p - 1) / 99.0)).toLong()
    }
    private fun updateChips() = chips.forEachIndexed { i, c -> c.background = pillBg(if (intArrayOf(1, 2, 3, 0)[i] == sel) "#3A3A3F" else "#1E1E22") }
    private fun refreshAdj() {
        val l = cur()
        pullRow.visibility = if (sel == 0) View.VISIBLE else View.GONE
        when (sel) {
            0 -> { adj.max = engine.evRange.upper - engine.evRange.lower; adj.progress = adjProg[0] }
            1, 2 -> { adj.max = 100; adj.progress = adjProg[sel] }
            3 -> { adj.max = ((l?.let { engine.wbModes(it).size } ?: 1) - 1).coerceAtLeast(0); adj.progress = adjProg[3].coerceAtMost(adj.max) }
        }
        adjText()
    }
    private fun adjText() {
        val l = cur(); val p = adjProg[sel]
        adjLabel.text = when (sel) {
            0 -> "EV %+.1f".format((p + engine.evRange.lower) * engine.evStep)
            1 -> if (p == 0 || l == null) "ISO Auto" else "ISO ${isoFor(p, l)}"
            2 -> if (p == 0 || l == null) "Shutter Auto" else fmtShut(shutFor(p, l))
            else -> l?.let { wbNames[engine.wbModes(it).getOrElse(p) { 1 }] } ?: "WB"
        }
    }
    private fun onAdj(p: Int) {
        adjProg[sel] = p; Prefs.put("adj$sel", p); val l = cur() ?: return
        when (sel) { 0 -> engine.setEv(p + engine.evRange.lower); 1 -> engine.setIso(isoFor(p, l)); 2 -> engine.setShutter(shutFor(p, l)); 3 -> { engine.setWb(p); Prefs.put("wb", p) } }
        adjText()
    }
    private fun readout(iso: Int, ns: Long, fd: Float) {
        val l = cur()
        chips[0].text = "ISO $iso"; chips[1].text = fmtShut(ns)
        chips[2].text = l?.let { wbNames[engine.wbModes(it).getOrElse(adjProg[3]) { 1 }] } ?: "WB"
        chips[3].text = "EV %+.1f".format((adjProg[0] + engine.evRange.lower) * engine.evStep)
        chips[0].setTextColor(if (adjProg[1] > 0) accent else txt); chips[1].setTextColor(if (adjProg[2] > 0) accent else txt)
        if (mf) focusLabel.text = if (fd < 0.05f) "∞" else "%.2f m".format(1 / fd)
    }

    // ---- looks ----
    private fun lookRow(pane: LinearLayout, name: String, max: Int, onP: (Int) -> Unit): SeekBar {
        val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val lbl = TextView(this).apply { text = "$name 100%"; setTextColor(txt); textSize = 12f; minWidth = dp(100) }; lookLabels[name] = lbl; r.addView(lbl)
        val s = styled(SeekBar(this).apply { this.max = max }, listener { p, u -> if (u) { onP(p); updateLookLabels() } })
        r.addView(s, LinearLayout.LayoutParams(0, W, 1f)); pane.addView(r); return s
    }
    private fun buildLookPane(): LinearLayout {
        val pane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(4)) }
        Looks.names.forEachIndexed { i, n ->
            val c = chip(n).apply { textSize = 11f; setOnClickListener { lookP.look = i; if (i > 0 && lookP.intensity < 0.05f) lookP.intensity = 1f; applyLook(); updateLookUi() } }
            presetChips += c; row.addView(c)
        }
        pane.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        sInt = lookRow(pane, "Intensity", 100) { lookP.intensity = it / 100f; applyLook() }
        sR = lookRow(pane, "Red", 200) { lookP.r = (it - 100) / 100f; applyLook() }
        sG = lookRow(pane, "Green", 200) { lookP.g = (it - 100) / 100f; applyLook() }
        sB = lookRow(pane, "Blue", 200) { lookP.b = (it - 100) / 100f; applyLook() }
        return pane
    }
    private fun applyLook() {
        val cm = Looks.matrix(lookP)
        tv.setLayerPaint(cm?.let { Paint().apply { colorFilter = ColorMatrixColorFilter(it) } })
        engine.look = cm
        cur()?.let { Looks.save(it, lookP) }
    }
    private fun loadLook(l: Lens) { lookP = Looks.load(l); updateLookUi(); applyLook() }   // colour settings are remembered per lens
    private fun updateLookUi() {
        presetChips.forEachIndexed { i, c -> c.background = pillBg(if (i == lookP.look) "#3A3A3F" else "#1E1E22"); c.setTextColor(if (i == lookP.look) accent else txt) }
        sInt.progress = (lookP.intensity * 100).roundToInt(); sR.progress = ((lookP.r + 1) * 100).roundToInt(); sG.progress = ((lookP.g + 1) * 100).roundToInt(); sB.progress = ((lookP.b + 1) * 100).roundToInt(); updateLookLabels()
    }

    private fun updateLookLabels() {
        lookLabels["Intensity"]?.text = "Intensity ${(lookP.intensity * 100).roundToInt()}%"
        lookLabels["Red"]?.text = "Red ${((lookP.r + 1) * 100).roundToInt()}%"; lookLabels["Green"]?.text = "Green ${((lookP.g + 1) * 100).roundToInt()}%"; lookLabels["Blue"]?.text = "Blue ${((lookP.b + 1) * 100).roundToInt()}%"
    }

    // ---- exposure bar, settings, motion ----
    private fun toggleExp() {
        val open = chipScroll.visibility != View.VISIBLE
        chipScroll.visibility = if (open) View.VISIBLE else View.GONE; adjBox.visibility = if (open) View.VISIBLE else View.GONE
        lensRow.visibility = if (open) View.GONE else if (isFront) View.INVISIBLE else View.VISIBLE
        expBtn.setTextColor(if (open) accent else txt)
        if (open) { updateChips(); refreshAdj() }
    }
    private fun restoreOnce() {
        if (restored) return; val l = cur() ?: return; restored = true
        engine.setEv(adjProg[0] + engine.evRange.lower); engine.setIso(isoFor(adjProg[1], l)); engine.setShutter(shutFor(adjProg[2], l))
    }
    private fun animateZoom(target: Float) {
        zoomAnim?.cancel()
        val t = target.coerceIn(minZ, maxZ)
        if (isRec() && lensFor(t) != activeLens) { toast("Lens can't change while recording"); return }
        zoomAnim = ValueAnimator.ofFloat(curZoom, t).apply { duration = 320; addUpdateListener { applyZoom(it.animatedValue as Float) }; start() }
    }
    /** The screen stays portrait; controls turn to follow the phone, so they are upright in landscape too. */
    private fun rotateUi(o: Int) {
        val vs = mutableListOf<View>(ratioBtn, resBtn, fpsBtn, hdrBtn, flashBtn, gridBtn, proBtn, thumb, flipView, expBtn); vs += pills.map { it.first }
        for (v in vs) { val c = v.rotation; val d = ((-o - c) % 360f + 540f) % 360f - 180f; v.animate().rotation(c + d).setDuration(250).start() }
    }
    private fun settingChip(label: String, value: () -> String, onClick: () -> Unit): TextView {
        val c = chip("$label: ${value()}").apply { setPadding(dp(14), dp(8), dp(14), dp(8)); textSize = 13f }
        c.setOnClickListener { onClick(); c.text = "$label: ${value()}" }; return c
    }
    private fun buildSettingsPane(): LinearLayout {
        val p = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        fun add(v: View) = p.addView(v, LinearLayout.LayoutParams(M, W).apply { topMargin = dp(6) })
        add(settingChip("JPEG quality", { "${engine.jpegQ}" }) { engine.jpegQ = when (engine.jpegQ) { 90 -> 95; 95 -> 98; else -> 90 }; Prefs.put("jq", engine.jpegQ) })
        add(settingChip("Preview", { if (engine.previewMax >= 1920) "1080p" else "720p" }) { engine.previewMax = if (engine.previewMax >= 1920) 1280 else 1920; Prefs.put("pv", if (engine.previewMax >= 1920) 1080 else 720); engine.setRes(resIdx) })
        add(settingChip("Haptics", { if (Prefs.int("hap", 1) == 1) "On" else "Off" }) { Prefs.put("hap", 1 - Prefs.int("hap", 1)) })
        val abModes = listOf(3, 1, 2, 0); val abNames = listOf("Auto", "50 Hz", "60 Hz", "Off")
        add(settingChip("Anti-flicker", { abNames[abModes.indexOf(engine.antiband).coerceAtLeast(0)] }) { engine.setAntibandingMode(abModes[(abModes.indexOf(engine.antiband) + 1) % 4]); Prefs.put("ab", engine.antiband) })
        add(settingChip("Debug log", { "view" }) { AlertDialog.Builder(this).setTitle("Zenith log").setMessage(DebugLog.tail(this)).setPositiveButton("Close", null).setNeutralButton("Clear") { _, _ -> DebugLog.clear(this) }.show() })
        return p
    }

    // ---- CLAUDE TESTING: experimental video modes (24/60/120 fps, 4K, 10-bit) ----
    private fun tSize() = when (tH) { 2160 -> Size(3840, 2160); 720 -> Size(1280, 720); else -> Size(1920, 1080) }
    private fun lensLabel(l: Lens) = String.format("%.1f", l.ratio).removeSuffix(".0") + "x · id" + l.logicalId
    private fun testSay(m: String) = runOnUiThread { testStatus.text = m; lastToast?.cancel(); lastToast = Toast.makeText(this, m, Toast.LENGTH_LONG).also { it.show() } }
    private fun choiceRow(title: String, labels: List<String>, sel: () -> Int, pick: (Int) -> Unit): View {
        val holder = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val cs = mutableListOf<TextView>()
        fun paint() = cs.forEachIndexed { i, c -> c.background = pillBg(if (i == sel()) "#3A3A3F" else "#1E1E22"); c.setTextColor(if (i == sel()) accent else txt) }
        labels.forEachIndexed { i, t -> val c = chip(t).apply { textSize = 11f; setOnClickListener { pick(i); paint(); refreshTest() } }; cs += c; holder.addView(c) }
        paint()
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(TextView(this).apply { text = title; setTextColor(dim); textSize = 11f; minWidth = dp(46) })
        row.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(holder) }, LinearLayout.LayoutParams(0, W, 1f))
        return row
    }
    private fun buildTestPane(): ScrollView {
        val p = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun add(v: View, top: Int = 6) = p.addView(v, LinearLayout.LayoutParams(M, W).apply { topMargin = dp(top) })
        tLens = engine.back.firstOrNull { it.ratio == 1f } ?: engine.back.firstOrNull()
        tH = Prefs.int("t_h", 1080).let { if (it in listOf(720, 1080, 2160)) it else 1080 }; tFps = Prefs.int("t_fps", 30).let { if (it in listOf(24, 30, 60, 120, 240)) it else 30 }
        tMethod = TMethod.values().getOrElse(Prefs.int("t_m", 0)) { TMethod.AUTO }
        tDr = Prefs.int("t_dr", 1).toLong().let { if (it in listOf(1L, 2L, 4L, 8L)) it else TestLab.STD }; tEis = Prefs.int("t_eis", 0) == 1
        val drVals = listOf(TestLab.STD, TestLab.HLG, TestLab.HDR10, TestLab.HDR10P); val fpsVals = listOf(24, 30, 60, 120, 240); val hVals = listOf(720, 1080, 2160)
        add(TextView(this).apply { text = "CLAUDE TESTING"; setTextColor(accent); textSize = 12f; letterSpacing = 0.15f; setTypeface(typeface, Typeface.BOLD) }, 0)
        add(TextView(this).apply { text = "Experimental video modes. Turn Test mode on, pick lens / size / fps / depth, then press the VIDEO shutter. The app measures what is really captured and only keeps a method that delivers it. SMVR (MediaTek slow motion) files are stamped as slow motion, so a real-time copy is written next to them. If a mode fails, tap Copy report and send it to Claude."; setTextColor(dim); textSize = 10f }, 2)
        add(choiceRow("Lens", engine.back.map { lensLabel(it) }, { engine.back.indexOf(tLens).coerceAtLeast(0) }, { tLens = engine.back[it] }))
        add(choiceRow("Size", listOf("720p", "1080p", "4K"), { hVals.indexOf(tH).coerceAtLeast(0) }, { tH = hVals[it] }))
        add(choiceRow("FPS", fpsVals.map { "$it" }, { fpsVals.indexOf(tFps).coerceAtLeast(0) }, { tFps = fpsVals[it] }))
        add(choiceRow("Depth", listOf("8-bit", "10-bit HLG", "HDR10", "HDR10+"), { drVals.indexOf(tDr).coerceAtLeast(0) }, { tDr = drVals[it] }))
        add(choiceRow("Method", TMethod.values().map { it.label }, { tMethod.ordinal }, { tMethod = TMethod.values()[it] }))
        testHint = TextView(this).apply { setTextColor(dim); textSize = 10f }; add(testHint, 4)
        customEdit = EditText(this).apply {
            setTextColor(txt); setHintTextColor(dim); textSize = 10f; typeface = Typeface.MONOSPACE; minLines = 3; gravity = Gravity.TOP
            hint = "Custom keys for method 'Custom', one per line:\ncom.mediatek.smvrfeature.smvrMode=1\n@session=0x8001  @burst=4  @range=120-120  @preview=0\n(prefix values b: l: f: for byte/long/float)"
            background = pillBg("#1E1E22", 10); setPadding(dp(8), dp(6), dp(8), dp(6)); setText(Prefs.str("t_custom", ""))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { Prefs.putStr("t_custom", e?.toString() ?: ""); if (::testHint.isInitialized) refreshTest() }
            })
        }
        add(customEdit, 4)
        add(settingChip("Test mode", { if (tOn) "ON" else "OFF" }) { toggleTest() })
        add(settingChip("Stabilisation", { if (tEis) "EIS on (can cap fps)" else "off" }) { tEis = !tEis; refreshTest() })
        lab.retime = Prefs.int("t_rt", 1) == 1
        add(settingChip("Real-time copy of slow-mo", { if (lab.retime) "ON" else "OFF" }) { lab.retime = !lab.retime; Prefs.put("t_rt", if (lab.retime) 1 else 0) })
        add(settingChip("Camera info", { "all lenses" }) { showDump() })
        add(settingChip("Debug log", { "view / copy" }) { showLog() })
        add(settingChip("Copy report", { "info + log" }) { copyText("Zenith report", report()) })
        add(settingChip("Clear log", { "" }) { DebugLog.clear(this); toast("Log cleared") })
        testStatus = TextView(this).apply { setTextColor(txt); textSize = 11f; text = "Ready" }; add(testStatus, 6)
        refreshTest()
        return ScrollView(this).apply { visibility = View.GONE; addView(p); layoutParams = LinearLayout.LayoutParams(M, dp(300)) }
    }
    private fun refreshTest() {
        lab.customText = customEdit.text.toString()
        Prefs.put("t_h", tH); Prefs.put("t_fps", tFps); Prefs.put("t_m", tMethod.ordinal); Prefs.put("t_dr", tDr.toInt()); Prefs.put("t_eis", if (tEis) 1 else 0)
        val l = tLens ?: return
        testHint.text = runCatching { lab.hint(l, tSize(), tFps, tDr) }.getOrDefault("")
        updateTestBadge()
    }
    private fun updateTestBadge() {
        fpsBtn.text = if (tOn) "🧪$tFps" else "${engine.wantFps}fps"; fpsBtn.setTextColor(if (tOn) accent else txt)
    }
    private fun toggleTest() {
        tOn = !tOn; if (tOn && !video) setVideo(true)
        updateTestBadge(); toast(if (tOn) "Test mode on: the VIDEO shutter uses the CLAUDE TESTING settings" else "Test mode off")
    }
    private fun testFire() {
        if (lab.active) { lab.stop(); return }
        val l = tLens ?: run { toast("No lens available"); return }
        val sz = tSize(); val f = tFps; val m = tMethod; val o = engine.orientation; val e = tEis; val dr = tDr
        testStatus.text = "Starting…"
        engine.release { lab.start(l, sz, f, m, o, e, dr) }
    }
    private fun report() = engine.back.joinToString("\n\n") { lab.describe(it) } + "\n\n===== LOG =====\n" + DebugLog.all(this, 40_000)
    private fun copyText(label: String, t: String) {
        (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText(label, t))
        toast("Copied ${t.length} characters")
    }
    /** Selectable text panel with a Copy button (stays open after copying) and Share. */
    private fun showText(title: String, src: String, bottom: Boolean) {
        val body = TextView(this).apply { text = src; textSize = 10f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true); setPadding(dp(14), dp(8), dp(14), dp(8)) }
        val scroll = ScrollView(this).apply { addView(body) }
        val dlg = AlertDialog.Builder(this).setTitle(title).setView(scroll).setPositiveButton("Copy", null).setNeutralButton("Share", null).setNegativeButton("Close", null).show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { copyText(title, src) }
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, src), title)) }
        if (bottom) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
    private fun showDump() { val t = engine.back.joinToString("\n\n") { lab.describe(it) }; DebugLog.w("CAMERA INFO\n$t"); showText("Camera info", t, false) }
    private fun showLog() = showText("Debug log", DebugLog.all(this), true)

    // ---- focus ----
    private fun toggleMf() {
        val l = cur() ?: return
        if (engine.minFocus(l) <= 0f) { toast("This lens has fixed focus"); return }
        setMf(!mf)
        if (mf) { focusSeek.progress = (engine.focusNorm(l) * 1000).toInt(); engine.setFocus(focusSeek.progress / 1000f) }
    }
    private fun setMf(b: Boolean) {
        mf = b; engine.setMf(b); afBtn.text = if (b) "MF" else "AF"; afBtn.setTextColor(if (b) accent else txt)
        val v = if (b) View.VISIBLE else View.GONE
        focusRow.visibility = v; aBtn.visibility = v; bBtn.visibility = v; rackBtn.visibility = v
    }
    private fun rack() {
        if (fa < 0 || fb < 0) { toast("Set A and B first"); return }
        ValueAnimator.ofInt(fa, fb).apply { duration = 2000; addUpdateListener { focusSeek.progress = it.animatedValue as Int; engine.setFocus(focusSeek.progress / 1000f) } }.start()
    }

    // ---- stabilisation ----
    private fun updateStab() {
        val l = cur() ?: return; val sl = engine.stabModes(l)
        if (sl.isNotEmpty() && engine.stab !in sl) engine.setStab(sl[0])
        stabBtn.text = listOf("OIS", "EIS", "OIS\n+EIS", "EIS\nonly").getOrNull(engine.stab.takeIf { sl.isNotEmpty() } ?: -1) ?: "—"
    }
    private fun cycleStab() {
        val l = cur() ?: return; val sl = engine.stabModes(l)
        if (sl.isEmpty()) { toast("No stabilisation on this lens"); return }
        val n = sl[(sl.indexOf(engine.stab) + 1) % sl.size]; engine.setStab(n); Prefs.put("stab", n); updateStab()
    }

    // ---- shared UI logic ----
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
    private fun setShutter(rec: Boolean) {
        shutter.background = GradientDrawable().apply {
            if (rec) { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(18).toFloat() } else shape = GradientDrawable.OVAL
            setColor(if (video) red else Color.WHITE); setStroke(dp(5), Color.parseColor("#66FFFFFF"))
        }
    }
    private fun updateResLabel() {
        resBtn.text = if (video) (if (uhd) "4K" else "HD") else engine.photoSizes().getOrNull(resIdx)?.let { "${(it.width * it.height / 1e6).roundToInt()}MP" } ?: "MP"
    }
    /** Vertical video: no ratio selector and no phi (Fibonacci) guide. */
    private fun updateVertical() {
        ratioBtn.visibility = if (video && vertical) View.GONE else View.VISIBLE
        grid.visibility = if (video && vertical && grid.style >= 2) View.GONE else View.VISIBLE
    }
    private fun setVideo(v: Boolean) {
        if (isRec()) return
        video = v; photoTab.setTextColor(if (v) dim else accent); videoTab.setTextColor(if (v) accent else dim)
        fpsBtn.visibility = if (v) View.VISIBLE else View.GONE; hdrBtn.visibility = if (v) View.GONE else View.VISIBLE
        setShutter(false); engine.setMode(if (v) Mode.VIDEO else Mode.PHOTO); updateVertical(); updateResLabel(); flashIdx = 0; applyFlash()
    }
    private fun onShutter() {
        if (counting) { counting = false; countdown.visibility = View.GONE; return }   // tap again cancels the timer
        val delay = if (video && isRec()) 0 else timerSecs
        if (delay > 0) { counting = true; countDown(delay); return }
        fire()
    }
    private fun countDown(n: Int) {
        if (!counting) return
        if (n == 0) { counting = false; countdown.visibility = View.GONE; fire(); return }
        countdown.text = "$n"; countdown.visibility = View.VISIBLE
        if (Prefs.int("hap", 1) == 1) countdown.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        ui.postDelayed({ countDown(n - 1) }, 1000)
    }
    private fun fire() {
        if (video && (tOn || lab.active)) { testFire(); return }
        if (video) engine.toggleRecord() else { engine.capture(); flash.animate().cancel(); flash.alpha = 0.6f; flash.animate().alpha(0f).setDuration(140).start() }
    }
    /** Photo: off / auto / on. Video: torch off / on. */
    private fun cycleFlash() { flashIdx = (flashIdx + 1) % (if (video) 2 else 3); applyFlash() }
    private fun applyFlash() {
        val f = if (video) (if (flashIdx % 2 == 1) 3 else 0) else flashIdx % 3
        engine.setFlashMode(f)
        flashBtn.text = if (video) (if (f == 3) "🔦 on" else "🔦 off") else listOf("⚡ off", "⚡ auto", "⚡ on")[f]
        flashBtn.setTextColor(if (f == 0) txt else accent)
    }
    private fun pullAction(k: Int, c: TextView) {
        when (k) {
            0 -> { pullA = adj.progress; c.setTextColor(accent) }
            1 -> { pullB = adj.progress; c.setTextColor(accent) }
            else -> {
                if (pullA < 0 || pullB < 0) { toast("Set A and B first"); return }
                ValueAnimator.ofInt(pullA, pullB).apply { duration = 4000; addUpdateListener { val v = it.animatedValue as Int; adj.progress = v; adjProg[0] = v; Prefs.put("adj0", v); engine.setEv(v + engine.evRange.lower); adjText() } }.start()
            }
        }
    }
    private fun loadThumb(u: Uri) = Thread {
        val bm = if (Build.VERSION.SDK_INT >= 29) runCatching { contentResolver.loadThumbnail(u, Size(160, 160), null) }.getOrNull() else null
        runOnUiThread { bm?.let { thumb.setImageBitmap(it) } }
    }.start()

    private fun toProgress(z: Float) = (ln(z / minZ) / ln(maxZ / minZ) * 1000).toInt().coerceIn(0, 1000)
    private fun lensFor(z: Float): Lens? = engine.back.lastOrNull { it.ratio <= z + 0.05f } ?: engine.back.firstOrNull()
    private fun applyZoom(z: Float) {
        val zz = z.coerceIn(minZ, maxZ)
        if (isFront) { engine.setZoom(zz.coerceAtLeast(1f)); updateUi(zz); return }
        val l = lensFor(zz) ?: return
        if (l != activeLens) {
            if (isRec()) { toast("Lens can't change while recording"); return }
            if (mf) setMf(false)
            activeLens = l; loadFps(l); engine.open(l, zz)
        } else engine.setZoom(zz)
        updateUi(zz)
    }
    private fun updateUi(z: Float) {
        curZoom = z; zoomLabel.text = String.format("Zoom %.1fx", z); seek.progress = toProgress(z)
        val selR = if (abs(z - 1.4f) < 0.05f && pills.any { it.second == 1.4f }) 1.4f else lensFor(z)?.ratio
        pills.forEach { (t, r) ->
            val s = r == selR
            t.text = if (s) String.format("%.1f", z).removeSuffix(".0") + "x" else String.format("%.1f", r).removeSuffix(".0")
            t.setTextColor(if (s) accent else txt); t.background = oval(if (s) "#3A3A3F" else "#26262B")
        }
    }

    private fun cur() = if (isFront) engine.front else activeLens
    private fun loadFps(l: Lens) { val f = Prefs.fps(l).let { if (it == 60 && !engine.supports60(l)) 30 else it }; engine.wantFps = f; fpsBtn.text = "${f}fps"; loadLook(l); updateTestBadge() }
    private fun toggleFps() {
        if (tOn) { toast("Test mode is on: change fps in CLAUDE TESTING"); return }
        val l = cur() ?: return
        val n = when (engine.wantFps) { 30 -> if (engine.supports60(l)) 60 else 24; 60 -> 24; else -> 30 }
        engine.setFps(n); Prefs.setFps(l, n); fpsBtn.text = "${n}fps"
    }
    private fun flipCamera() {
        if (isRec()) { toast("Can't flip while recording"); return }
        isFront = !isFront; if (mf) setMf(false)
        tv.scaleX = if (isFront) -1f else 1f            // mirrored selfie preview (saved files are not mirrored)
        lensRow.visibility = if (isFront) View.INVISIBLE else View.VISIBLE
        if (isFront) { activeLens = engine.front; engine.front?.let { loadFps(it); engine.open(it, 1f) } } else { activeLens = null; applyZoom(1f) }
        updateUi(1f)
    }
    private fun resumeCamera() {
        if (lab.active) return   // the testing lab still owns the camera; it calls this again when done
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED || !tv.isAvailable) return
        isFront = false; tv.scaleX = 1f; lensRow.visibility = View.VISIBLE; activeLens = null; applyZoom(1f)   // always opens at 1x on the main lens
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { resumeCamera() }
    override fun onResume() { super.onResume(); orient.enable(); resumeCamera() }
    override fun onPause() { orient.disable(); lab.stop(); engine.close(); activeLens = null; super.onPause() }
}
