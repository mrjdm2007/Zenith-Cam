package com.zenith.camera

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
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
    private val ratioNames = listOf("4:3", "16:9", "16:10"); private val gridNames = listOf("Off", "3×3", "φ")

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Prefs.init(this); DebugLog.init(this)
        tv = TextureView(this)
        engine = CameraEngine(this, tv) { m -> DebugLog.w(m); runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() } }
        minZ = engine.back.firstOrNull()?.ratio ?: 1f
        maxZ = ((engine.back.lastOrNull()?.ratio ?: 1f) * 4f).coerceIn(2f, 10f)
        adjProg[0] = -engine.evRange.lower
        buildUi()
        engine.onPreview = { s: Size -> runOnUiThread { val w = resources.displayMetrics.widthPixels; stage.layoutParams = FrameLayout.LayoutParams(w, w * s.width / s.height, Gravity.TOP).apply { topMargin = dp(52) } } }
        engine.onSaved = { u, v -> lastUri = u; lastIsVideo = v; loadThumb(u) }
        engine.onRecording = { r -> runOnUiThread { setShutter(r); if (r) { secs = 0; timer.text = "●  00:00"; timer.visibility = View.VISIBLE; ui.postDelayed(tick, 1000) } else { ui.removeCallbacks(tick); timer.visibility = View.GONE } } }
        engine.onSession = { runOnUiThread { updateResLabel(); refreshAdj(); updateStab() } }
        engine.onReadout = { iso, ns, fd -> runOnUiThread { readout(iso, ns, fd) } }
        orient = object : OrientationEventListener(this) {
            override fun onOrientationChanged(d: Int) {
                if (d == ORIENTATION_UNKNOWN) return
                val o = ((d + 45) / 90 * 90) % 360; engine.orientation = o
                val v = o == 0 || o == 180
                if (v != vertical) { vertical = v; engine.setVertical(v); runOnUiThread { updateVertical() } }
            }
        }
        ratioIdx = Prefs.int("ratio", 0); engine.setRatio(ratioIdx); ratioBtn.text = ratioNames[ratioIdx]
        uhd = Prefs.int("uhd", 0) == 1; engine.setUhd(uhd)
        grid.style = Prefs.int("grid", 0); tintGrid()
        adjProg[3] = Prefs.int("wb", 0); engine.setWb(adjProg[3]); engine.setStab(Prefs.int("stab", -1))
        hdrOn = Prefs.int("hdr", 0) == 1; engine.hdr = hdrOn; hdrBtn.setTextColor(if (hdrOn) accent else txt)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = resumeCamera()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
    }

    private fun chip(t: String) = TextView(this).apply { text = t; textSize = 12f; setTextColor(txt); gravity = Gravity.CENTER; setPadding(dp(10), dp(6), dp(10), dp(6)); background = pillBg("#1E1E22"); layoutParams = LinearLayout.LayoutParams(W, W).apply { setMargins(dp(3), 0, dp(3), 0) } }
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
        ratioBtn = chip("4:3").apply { setOnClickListener { if (!engine.recording) { ratioIdx = (ratioIdx + 1) % 3; text = ratioNames[ratioIdx]; Prefs.put("ratio", ratioIdx); resIdx = 0; engine.setRatio(ratioIdx) } } }
        resBtn = chip("MP").apply { setOnClickListener { onRes() } }
        fpsBtn = chip("30").apply { visibility = View.GONE; setOnClickListener { toggleFps() } }
        gridBtn = icon(R.drawable.ic_grid, 36).apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)); setOnClickListener { grid.style = (grid.style + 1) % 3; Prefs.put("grid", grid.style); tintGrid(); updateVertical() } }
        proBtn = chip("PRO").apply { setOnClickListener { togglePro() } }
        hdrBtn = chip("HDR").apply { setOnClickListener { hdrOn = !hdrOn; engine.hdr = hdrOn; Prefs.put("hdr", if (hdrOn) 1 else 0); setTextColor(if (hdrOn) accent else txt) } }
        listOf(ratioBtn, resBtn, fpsBtn, hdrBtn, gridBtn, proBtn).forEach { top.addView(it) }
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
        focusRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        focusLabel = TextView(this).apply { setTextColor(txt); textSize = 12f; minWidth = dp(76); text = "∞" }
        focusSeek = styled(SeekBar(this).apply { max = 1000 }, listener { p, u -> if (u) engine.setFocus(p / 1000f) })
        focusRow.addView(focusLabel); focusRow.addView(focusSeek, LinearLayout.LayoutParams(0, W, 1f))
        manualPane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listOf<View>(zRow, chipRow, adjRow, row2, focusRow).forEach { manualPane.addView(it) }
        lookPane = buildLookPane()
        val tabRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(6)) }
        val tabM = chip("MANUAL").apply { setTextColor(accent) }; val tabL = chip("LOOK")
        tabM.setOnClickListener { manualPane.visibility = View.VISIBLE; lookPane.visibility = View.GONE; tabM.setTextColor(accent); tabL.setTextColor(txt) }
        tabL.setOnClickListener { manualPane.visibility = View.GONE; lookPane.visibility = View.VISIBLE; tabL.setTextColor(accent); tabM.setTextColor(txt) }
        tabRow.addView(tabM); tabRow.addView(tabL)
        pro.addView(tabRow); pro.addView(manualPane); pro.addView(lookPane)

        // lens selector (floating pill)
        lensRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(dp(6), dp(5), dp(6), dp(5)); background = pillBg("#A6000000", 26) }
        (engine.back.map { it.ratio } + 1.4f).distinct().sorted().forEach { r -> val t = roundBtn("", 42, 13f).apply { setOnClickListener { applyZoom(r) } }; pills += t to r; lensRow.addView(t) }
        val modes = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(8)) }
        photoTab = TextView(this).apply { text = "PHOTO"; textSize = 13f; letterSpacing = 0.15f; setPadding(dp(18), dp(4), dp(18), dp(4)); setOnClickListener { setVideo(false) } }
        videoTab = TextView(this).apply { text = "VIDEO"; textSize = 13f; letterSpacing = 0.15f; setPadding(dp(18), dp(4), dp(18), dp(4)); setOnClickListener { setVideo(true) } }
        modes.addView(photoTab); modes.addView(videoTab)
        thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = pillBg("#26262B", 12); clipToOutline = true; outlineProvider = ViewOutlineProvider.BACKGROUND
            setOnClickListener { lastUri?.let { u -> try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, if (lastIsVideo) "video/mp4" else "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (_: Exception) {} } } }
        shutter = View(this).apply { setOnClickListener { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onShutter() } }
        val flip = icon(R.drawable.ic_flip, 52).apply { background = oval("#26262B"); setOnClickListener { flipCamera() } }
        val shutterRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        shutterRow.addView(slot(thumb, 52)); shutterRow.addView(slot(shutter, 74)); shutterRow.addView(slot(flip, 52))
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(24), dp(12), dp(14)); background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x000B0B0D, 0xF20B0B0D.toInt())) }
        bottom.addView(pro, LinearLayout.LayoutParams(M, W).apply { bottomMargin = dp(10) })
        bottom.addView(lensRow, LinearLayout.LayoutParams(W, W).apply { gravity = Gravity.CENTER_HORIZONTAL })
        bottom.addView(modes); bottom.addView(shutterRow, LinearLayout.LayoutParams(M, W))
        root.addView(bottom, FrameLayout.LayoutParams(M, W, Gravity.BOTTOM))
        setContentView(root); setVideo(false); updateUi(1f); updateChips(); refreshAdj()
    }

    private fun tintGrid() { gridBtn.setColorFilter(if (grid.style == 0) dim else accent); Toast.makeText(this, "Grid: ${gridNames[grid.style]}", Toast.LENGTH_SHORT).show() }
    private fun togglePro() { val open = pro.visibility != View.VISIBLE; pro.visibility = if (open) View.VISIBLE else View.GONE; proBtn.setTextColor(if (open) accent else txt); if (!open) { sel = 0; updateChips(); refreshAdj() } }
    private fun flashZoom() { zoomToast.text = String.format("%.1fx", curZoom); zoomToast.animate().cancel(); zoomToast.alpha = 1f; zoomToast.animate().alpha(0f).setStartDelay(600).setDuration(300).start() }
    private fun onRes() {
        if (engine.recording) return
        if (video) { uhd = !uhd; engine.setUhd(uhd); Prefs.put("uhd", if (uhd) 1 else 0); updateResLabel() }
        else { val n = engine.photoSizes().size; if (n > 1) { resIdx = (resIdx + 1) % n; engine.setRes(resIdx); updateResLabel() } }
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
        adjProg[sel] = p; val l = cur() ?: return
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
        r.addView(TextView(this).apply { text = name; setTextColor(txt); textSize = 12f; minWidth = dp(76) })
        val s = styled(SeekBar(this).apply { this.max = max }, listener { p, u -> if (u) onP(p) })
        r.addView(s, LinearLayout.LayoutParams(0, W, 1f)); pane.addView(r); return s
    }
    private fun buildLookPane(): LinearLayout {
        val pane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(4)) }
        Looks.names.forEachIndexed { i, n ->
            val c = chip(n).apply { textSize = 11f; setOnClickListener { lookP.look = i; if (i > 0 && lookP.intensity < 0.05f) lookP.intensity = 1f; applyLook(); updateLookUi() } }
            presetChips += c; row.addView(c)
        }
        pane.addView(row)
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
        sInt.progress = (lookP.intensity * 100).roundToInt(); sR.progress = ((lookP.r + 1) * 100).roundToInt(); sG.progress = ((lookP.g + 1) * 100).roundToInt(); sB.progress = ((lookP.b + 1) * 100).roundToInt()
    }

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
        grid.visibility = if (video && vertical && grid.style == 2) View.GONE else View.VISIBLE
    }
    private fun setVideo(v: Boolean) {
        if (engine.recording) return
        video = v; photoTab.setTextColor(if (v) dim else accent); videoTab.setTextColor(if (v) accent else dim)
        fpsBtn.visibility = if (v) View.VISIBLE else View.GONE; hdrBtn.visibility = if (v) View.GONE else View.VISIBLE
        setShutter(false); engine.setMode(if (v) Mode.VIDEO else Mode.PHOTO); updateVertical(); updateResLabel()
    }
    private fun onShutter() {
        if (video) engine.toggleRecord() else { engine.capture(); flash.animate().cancel(); flash.alpha = 0.6f; flash.animate().alpha(0f).setDuration(140).start() }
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
            if (engine.recording) { toast("Lens can't change while recording"); return }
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
    private fun loadFps(l: Lens) { val f = Prefs.fps(l).let { if (it == 60 && !engine.supports60(l)) 30 else it }; engine.wantFps = f; fpsBtn.text = "${f}fps"; loadLook(l) }
    private fun toggleFps() {
        val l = cur() ?: return
        val n = when (engine.wantFps) { 30 -> if (engine.supports60(l)) 60 else 24; 60 -> 24; else -> 30 }
        engine.setFps(n); Prefs.setFps(l, n); fpsBtn.text = "${n}fps"
    }
    private fun flipCamera() {
        if (engine.recording) { toast("Can't flip while recording"); return }
        isFront = !isFront; if (mf) setMf(false)
        tv.scaleX = if (isFront) -1f else 1f            // mirrored selfie preview (saved files are not mirrored)
        lensRow.visibility = if (isFront) View.INVISIBLE else View.VISIBLE
        if (isFront) { activeLens = engine.front; engine.front?.let { loadFps(it); engine.open(it, 1f) } } else { activeLens = null; applyZoom(1f) }
        updateUi(1f)
    }
    private fun resumeCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED || !tv.isAvailable) return
        isFront = false; tv.scaleX = 1f; lensRow.visibility = View.VISIBLE; activeLens = null; applyZoom(1f)   // always opens at 1x on the main lens
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { resumeCamera() }
    override fun onResume() { super.onResume(); orient.enable(); resumeCamera() }
    override fun onPause() { orient.disable(); engine.close(); activeLens = null; super.onPause() }
}
