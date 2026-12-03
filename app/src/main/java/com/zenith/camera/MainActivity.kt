package com.zenith.camera

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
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
    private val bg = Color.parseColor("#0B0B0D"); private val accent = Color.parseColor("#FFB300"); private val txt = Color.parseColor("#EDEDED"); private val red = Color.parseColor("#E53935")
    private val M = ViewGroup.LayoutParams.MATCH_PARENT; private val W = ViewGroup.LayoutParams.WRAP_CONTENT
    private lateinit var tv: TextureView; private lateinit var engine: CameraEngine
    private lateinit var stage: FrameLayout; private lateinit var grid: GridView; private lateinit var ring: View; private lateinit var flash: View
    private lateinit var zoomLabel: TextView; private lateinit var seek: SeekBar
    private lateinit var ratioBtn: TextView; private lateinit var resBtn: TextView; private lateinit var gridBtn: TextView; private lateinit var fpsBtn: TextView; private lateinit var moreBtn: TextView
    private lateinit var stabBtn: TextView; private lateinit var afBtn: TextView; private lateinit var kBtn: TextView; private lateinit var aBtn: TextView; private lateinit var bBtn: TextView; private lateinit var rackBtn: TextView
    private lateinit var adv: LinearLayout; private lateinit var focusRow: LinearLayout; private lateinit var focusSeek: SeekBar; private lateinit var focusLabel: TextView
    private lateinit var adj: SeekBar; private lateinit var adjLabel: TextView
    private val chips = mutableListOf<TextView>()
    private lateinit var shutter: View; private lateinit var thumb: ImageView; private lateinit var timer: TextView
    private lateinit var photoTab: TextView; private lateinit var videoTab: TextView
    private lateinit var orient: OrientationEventListener
    private val ui = Handler(Looper.getMainLooper())
    private val pills = mutableListOf<Pair<TextView, Float>>()
    private var isFront = false; private var activeLens: Lens? = null; private var video = false; private var vertical = true
    private var minZ = 1f; private var maxZ = 1f; private var ratioIdx = 0; private var resIdx = 0; private var uhd = false
    private var secs = 0; private var lastUri: Uri? = null; private var lastIsVideo = false
    private var sel = 0; private val adjProg = intArrayOf(0, 0, 0, 0); private var mf = false; private var fa = -1; private var fb = -1
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun oval(c: String) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor(c)) }
    private fun pillBg(c: String) = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(Color.parseColor(c)) }
    private val tick = object : Runnable { override fun run() { secs++; timer.text = "●  %02d:%02d".format(secs / 60, secs % 60); ui.postDelayed(this, 1000) } }
    private val wbNames = mapOf(1 to "Auto", 5 to "Daylight", 6 to "Cloudy", 2 to "Tungsten", 3 to "Fluor.", 8 to "Shade")

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Prefs.init(this); DebugLog.init(this)
        tv = TextureView(this)
        engine = CameraEngine(this, tv) { m -> DebugLog.w(m); runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() } }
        minZ = engine.back.firstOrNull()?.ratio ?: 1f
        maxZ = ((engine.back.lastOrNull()?.ratio ?: 1f) * 4f).coerceIn(2f, 10f)
        adjProg[0] = -engine.evRange.lower
        buildUi()
        engine.onPreview = { s: Size -> runOnUiThread { stage.layoutParams = FrameLayout.LayoutParams(resources.displayMetrics.widthPixels, resources.displayMetrics.widthPixels * s.width / s.height, Gravity.CENTER_VERTICAL) } }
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
        // remembered preferences
        ratioIdx = Prefs.int("ratio", 0); engine.setRatio(ratioIdx); ratioBtn.text = listOf("4:3", "16:9", "16:10")[ratioIdx]
        uhd = Prefs.int("uhd", 0) == 1; engine.setUhd(uhd); kBtn.text = if (uhd) "4K" else "HD"
        grid.style = Prefs.int("grid", 0); gridBtn.text = listOf("Grid", "3×3", "φ")[grid.style]
        adjProg[3] = Prefs.int("wb", 0); engine.setWb(adjProg[3]); engine.setStab(Prefs.int("stab", -1))
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = resumeCamera()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
    }

    private fun btn(t: String, size: Int = 40, sz: Float = 12f) = TextView(this).apply { text = t; textSize = sz; setTextColor(txt); gravity = Gravity.CENTER; background = oval("#1E1E22"); layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(5), 0, dp(5), 0) } }
    private fun slot(v: View, size: Int) = FrameLayout(this).apply { addView(v, FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER)); layoutParams = LinearLayout.LayoutParams(0, W, 1f) }
    private fun styled(s: SeekBar, l: SeekBar.OnSeekBarChangeListener) = s.apply { progressTintList = android.content.res.ColorStateList.valueOf(accent); thumbTintList = progressTintList; setOnSeekBarChangeListener(l) }
    private fun listener(f: (Int, Boolean) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) = f(p, u)
        override fun onStartTrackingTouch(s: SeekBar) {}; override fun onStopTrackingTouch(s: SeekBar) {}
    }

    private fun buildUi() {
        val sw = resources.displayMetrics.widthPixels
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        stage = FrameLayout(this); grid = GridView(this)
        ring = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0); setStroke(dp(2), accent) }; alpha = 0f }
        flash = View(this).apply { setBackgroundColor(Color.WHITE); alpha = 0f }
        stage.addView(tv, FrameLayout.LayoutParams(M, M)); stage.addView(grid, FrameLayout.LayoutParams(M, M)); stage.addView(flash, FrameLayout.LayoutParams(M, M))
        stage.addView(ring, FrameLayout.LayoutParams(dp(64), dp(64)))
        stage.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_UP && !mf) { engine.tap(e.x / stage.width, e.y / stage.height); ring.x = e.x - dp(32); ring.y = e.y - dp(32); ring.animate().cancel(); ring.alpha = 1f; ring.animate().alpha(0f).setStartDelay(700).setDuration(300).start() }; true }
        root.addView(stage, FrameLayout.LayoutParams(sw, sw * 16 / 9, Gravity.CENTER_VERTICAL))
        root.addView(TextView(this).apply { text = "Z E N I T H"; setTextColor(txt); textSize = 13f; gravity = Gravity.CENTER; setPadding(0, dp(18), 0, dp(10)) }, FrameLayout.LayoutParams(M, W, Gravity.TOP))
        timer = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(12), dp(4), dp(12), dp(4)); visibility = View.GONE; background = pillBg("#E53935") }
        root.addView(timer, FrameLayout.LayoutParams(W, W, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(52) })

        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(20), dp(8), dp(20), dp(16)); setBackgroundColor(Color.parseColor("#CC0B0B0D")) }
        // shared adjust slider (EV by default; ISO / shutter / WB when chosen in the exposure panel)
        val adjRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        adjLabel = TextView(this).apply { setTextColor(txt); textSize = 12f; minWidth = dp(76) }
        adj = styled(SeekBar(this), listener { p, u -> if (u) onAdj(p) })
        adjRow.addView(adjLabel); adjRow.addView(adj, LinearLayout.LayoutParams(0, W, 1f))
        zoomLabel = TextView(this).apply { setTextColor(accent); textSize = 15f; gravity = Gravity.CENTER }
        seek = styled(SeekBar(this).apply { max = 1000 }, listener { p, u -> if (u) applyZoom(minZ * exp(p / 1000f * ln(maxZ / minZ))) })
        val lensRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(4)) }
        (engine.back.map { it.ratio } + 1.4f).distinct().sorted().forEach { r -> val t = btn("", 44, 13f).apply { setOnClickListener { applyZoom(r) } }; pills += t to r; lensRow.addView(t) }

        // main tools
        val tools = LinearLayout(this).apply { gravity = Gravity.CENTER }
        ratioBtn = btn("4:3").apply { setOnClickListener { if (!engine.recording) { ratioIdx = (ratioIdx + 1) % 3; text = listOf("4:3", "16:9", "16:10")[ratioIdx]; Prefs.put("ratio", ratioIdx); resIdx = 0; engine.setRatio(ratioIdx) } } }
        resBtn = btn("MP", 40, 10f).apply { setOnClickListener { val n = engine.photoSizes().size; if (!video && n > 1 && !engine.recording) { resIdx = (resIdx + 1) % n; engine.setRes(resIdx); updateResLabel() } } }
        gridBtn = btn("Grid").apply { setOnClickListener { grid.style = (grid.style + 1) % 3; text = listOf("Grid", "3×3", "φ")[grid.style]; Prefs.put("grid", grid.style); updateVertical() } }
        fpsBtn = btn("30").apply { setOnClickListener { toggleFps() } }
        moreBtn = btn("⋯", 40, 18f).apply { setOnClickListener { adv.visibility = if (adv.visibility == View.VISIBLE) View.GONE else View.VISIBLE; if (adv.visibility == View.GONE) { sel = 0; updateChips(); refreshAdj() } } }
        listOf(ratioBtn, resBtn, gridBtn, fpsBtn, moreBtn).forEach { tools.addView(it) }

        // advanced: exposure chips, stabilisation, AF/MF, 4K, focus tools
        adv = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = View.GONE; setPadding(0, dp(8), 0, 0) }
        val chipRow = LinearLayout(this).apply { gravity = Gravity.CENTER }
        listOf("ISO", "SHUTTER", "WB", "EV").forEachIndexed { i, n ->
            val c = TextView(this).apply { text = n; textSize = 11f; setTextColor(txt); gravity = Gravity.CENTER; setPadding(dp(10), dp(6), dp(10), dp(6)); background = pillBg("#1E1E22")
                layoutParams = LinearLayout.LayoutParams(W, W).apply { setMargins(dp(4), 0, dp(4), 0) }
                setOnClickListener { sel = intArrayOf(1, 2, 3, 0)[i]; updateChips(); refreshAdj() } }
            chips += c; chipRow.addView(c)
        }
        val row2 = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) }
        stabBtn = btn("—", 40, 9f).apply { setOnClickListener { cycleStab() } }
        afBtn = btn("AF").apply { setOnClickListener { toggleMf() } }
        kBtn = btn("HD").apply { setOnClickListener { if (!engine.recording) { uhd = !uhd; engine.setUhd(uhd); Prefs.put("uhd", if (uhd) 1 else 0); text = if (uhd) "4K" else "HD" } } }
        aBtn = btn("A").apply { visibility = View.GONE; setOnClickListener { fa = focusSeek.progress; setTextColor(accent) } }
        bBtn = btn("B").apply { visibility = View.GONE; setOnClickListener { fb = focusSeek.progress; setTextColor(accent) } }
        rackBtn = btn("Rack", 40, 10f).apply { visibility = View.GONE; setOnClickListener { rack() } }
        listOf(stabBtn, afBtn, kBtn, aBtn, bBtn, rackBtn).forEach { row2.addView(it) }
        focusRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        focusLabel = TextView(this).apply { setTextColor(txt); textSize = 12f; minWidth = dp(76); text = "∞" }
        focusSeek = styled(SeekBar(this).apply { max = 1000 }, listener { p, u -> if (u) engine.setFocus(p / 1000f) })
        focusRow.addView(focusLabel); focusRow.addView(focusSeek, LinearLayout.LayoutParams(0, W, 1f))
        adv.addView(chipRow); adv.addView(row2); adv.addView(focusRow)

        val modes = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(6)) }
        photoTab = TextView(this).apply { text = "PHOTO"; textSize = 13f; setPadding(dp(16), dp(4), dp(16), dp(4)); setOnClickListener { setVideo(false) } }
        videoTab = TextView(this).apply { text = "VIDEO"; textSize = 13f; setPadding(dp(16), dp(4), dp(16), dp(4)); setOnClickListener { setVideo(true) } }
        modes.addView(photoTab); modes.addView(videoTab)
        thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#1E1E22")) }; clipToOutline = true; outlineProvider = ViewOutlineProvider.BACKGROUND
            setOnClickListener { lastUri?.let { u -> try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, if (lastIsVideo) "video/mp4" else "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (_: Exception) {} } } }
        shutter = View(this).apply { setOnClickListener { onShutter() } }
        val flip = btn("⟲", 52, 20f).apply { setOnClickListener { flipCamera() } }
        val shutterRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        shutterRow.addView(slot(thumb, 52)); shutterRow.addView(slot(shutter, 72)); shutterRow.addView(slot(flip, 52))
        listOf<View>(adjRow, zoomLabel, seek, lensRow, tools, adv, modes).forEach { panel.addView(it) }
        panel.addView(shutterRow, LinearLayout.LayoutParams(M, W))
        root.addView(panel, FrameLayout.LayoutParams(M, W, Gravity.BOTTOM))
        setContentView(root); setVideo(false); updateUi(1f); updateChips(); refreshAdj()
    }

    // ---- exposure panel ----
    private fun fmtShut(ns: Long) = if (ns <= 0) "--" else if (ns >= 500_000_000) "%.1fs".format(ns / 1e9) else "1/%d".format((1e9 / ns).roundToInt())
    private fun isoFor(p: Int, l: Lens): Int { if (p == 0) return 0; val r = engine.isoRange(l) ?: return 0; return (r.lower * Math.pow(r.upper.toDouble() / r.lower, (p - 1) / 99.0)).toInt() }
    private fun shutFor(p: Int, l: Lens): Long {
        if (p == 0) return 0; val r = engine.shutRange(l) ?: return 0
        val hi = minOf(r.upper, if (video) 1_000_000_000L / engine.wantFps else 250_000_000L)
        return (r.lower * Math.pow(hi.toDouble() / r.lower, (p - 1) / 99.0)).toLong()
    }
    private fun updateChips() = chips.forEachIndexed { i, c -> val s = intArrayOf(1, 2, 3, 0)[i] == sel; c.background = pillBg(if (s) "#3A3A3F" else "#1E1E22") }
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
            if (rec) { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(16).toFloat() } else shape = GradientDrawable.OVAL
            setColor(if (video) red else Color.WHITE); setStroke(dp(5), Color.parseColor("#66FFFFFF"))
        }
    }
    private fun updateResLabel() {
        val s = engine.photoSizes().getOrNull(resIdx)
        resBtn.text = s?.let { "${(it.width * it.height / 1e6).roundToInt()}\nMP" } ?: "MP"; resBtn.alpha = if (video) 0.4f else 1f
    }
    /** Vertical video: no ratio selector and no phi (Fibonacci) guide. */
    private fun updateVertical() {
        ratioBtn.visibility = if (video && vertical) View.GONE else View.VISIBLE
        grid.visibility = if (video && vertical && grid.style == 2) View.GONE else View.VISIBLE
    }
    private fun setVideo(v: Boolean) {
        if (engine.recording) return
        video = v; photoTab.setTextColor(if (v) txt else accent); videoTab.setTextColor(if (v) accent else txt)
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
    private fun seekZoom() = minZ * exp(seek.progress / 1000f * ln(maxZ / minZ))

    private fun applyZoom(z: Float) {
        val zz = z.coerceIn(minZ, maxZ)
        if (isFront) { engine.setZoom(zz.coerceAtLeast(1f)); updateUi(zz); return }
        val l = lensFor(zz) ?: return
        if (l != activeLens) {
            if (engine.recording) { toast("Lens can't change while recording"); updateUi(seekZoom()); return }
            if (mf) setMf(false)
            activeLens = l; loadFps(l); engine.open(l, zz)
        } else engine.setZoom(zz)
        updateUi(zz)
    }

    private fun updateUi(z: Float) {
        zoomLabel.text = String.format("%.1fx", z); seek.progress = toProgress(z)
        pills.forEach { (t, r) ->
            val sel = abs(r - z) < 0.05f; val n = String.format("%.1f", r).removeSuffix(".0")
            t.text = if (sel) n + "x" else n; t.setTextColor(if (sel) accent else txt); t.background = oval(if (sel) "#3A3A3F" else "#1E1E22")
        }
    }

    private fun cur() = if (isFront) engine.front else activeLens
    private fun loadFps(l: Lens) { val f = Prefs.fps(l).let { if (it == 60 && !engine.supports60(l)) 30 else it }; engine.wantFps = f; fpsBtn.text = "$f" }
    private fun toggleFps() {
        val l = cur() ?: return
        val n = when (engine.wantFps) { 30 -> if (engine.supports60(l)) 60 else 24; 60 -> 24; else -> 30 }
        engine.setFps(n); Prefs.setFps(l, n); fpsBtn.text = "$n"
    }
    private fun flipCamera() {
        if (engine.recording) { toast("Can't flip while recording"); return }
        isFront = !isFront; if (mf) setMf(false)
        if (isFront) { activeLens = engine.front; engine.front?.let { loadFps(it); engine.open(it, 1f) } } else { activeLens = null; applyZoom(1f) }
        updateUi(1f)
    }
    private fun resumeCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED || !tv.isAvailable) return
        isFront = false; activeLens = null; applyZoom(1f)   // always opens at 1x on the main lens
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { resumeCamera() }
    override fun onResume() { super.onResume(); orient.enable(); resumeCamera() }
    override fun onPause() { orient.disable(); engine.close(); activeLens = null; super.onPause() }
}
