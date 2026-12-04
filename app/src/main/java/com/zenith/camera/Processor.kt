package com.zenith.camera

import android.content.Context
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.media.ExifInterface
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.effect.SingleColorLut
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/** Photo Looks, 2-frame HDR (Ultra HDR on Android 14+), and Look baking for video. */
object Processor {
    private fun sample(w: Int, h: Int): Int { var s = 1; while (w.toLong() * h / (s.toLong() * s) > 13_000_000L) s *= 2; return s }
    private fun bounds(b: ByteArray): Pair<Int, Int> { val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(b, 0, b.size, o); return o.outWidth to o.outHeight }
    private fun decode(b: ByteArray, s: Int) = BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })!!
    private fun degrees(b: ByteArray) = when (ExifInterface(ByteArrayInputStream(b)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
    private fun rotate(bm: Bitmap, d: Int) = if (d == 0) bm else Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, Matrix().apply { postRotate(d.toFloat()) }, true)
    private fun colorize(bm: Bitmap, cm: ColorMatrix): Bitmap {
        val o = Bitmap.createBitmap(bm.width, bm.height, Bitmap.Config.ARGB_8888)
        Canvas(o).drawBitmap(bm, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(cm) }); return o
    }
    private fun jpeg(bm: Bitmap): ByteArray { val s = ByteArrayOutputStream(); bm.compress(Bitmap.CompressFormat.JPEG, 95, s); return s.toByteArray() }

    /** Saves the shot as-is, or with the Look applied (processed at up to ~13 MP). */
    fun photo(ctx: Context, bytes: ByteArray, cm: ColorMatrix?): Uri {
        if (cm == null) return Storage.saveJpeg(ctx, bytes)
        val (w, h) = bounds(bytes)
        return Storage.saveJpeg(ctx, jpeg(rotate(colorize(decode(bytes, sample(w, h)), cm), degrees(bytes))))
    }

    private val toLin = FloatArray(256) { i -> val c = i / 255.0; (if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)).toFloat() }
    private val enc = IntArray(4096) { i -> val l = i / 4095.0; (255 * (if (l <= 0.0031308) 12.92 * l else 1.055 * Math.pow(l, 1 / 2.4) - 0.055)).roundToInt().coerceIn(0, 255) }
    private fun e(v: Float) = enc[(v.coerceIn(0f, 1f) * 4095f).toInt()]

    /** n = normal exposure, u = 2 stops under. Highlights come from u; the SDR base is tone-mapped and a gain map restores the range. */
    fun hdr(ctx: Context, n: ByteArray, u: ByteArray, cm: ColorMatrix?): Uri {
        val (w0, h0) = bounds(n); val sm = sample(w0, h0)
        val ba = decode(n, sm); val bb = decode(u, sm)
        if (ba.width != bb.width || ba.height != bb.height) return photo(ctx, n, cm)
        val w = ba.width; val h = ba.height
        val pa = IntArray(w * h); ba.getPixels(pa, 0, w, 0, 0, w, h); ba.recycle()
        val pb = IntArray(w * h); bb.getPixels(pb, 0, w, 0, 0, w, h); bb.recycle()
        val gw = (w + 3) / 4; val gh = (h + 3) / 4; val gain = IntArray(gw * gh)
        val (adx, ady) = align(pa, pb, w, h)   // handheld shift between the two frames
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x; val ca = pa[i]; val cb = pb[(y + ady).coerceIn(0, h - 1) * w + (x + adx).coerceIn(0, w - 1)]
            val ar = toLin[(ca shr 16) and 255]; val ag = toLin[(ca shr 8) and 255]; val ab = toLin[ca and 255]
            val br = toLin[(cb shr 16) and 255] * 4f; val bg = toLin[(cb shr 8) and 255] * 4f; val bl = toLin[cb and 255] * 4f
            val la = 0.2126f * ar + 0.7152f * ag + 0.0722f * ab; val lb = 0.2126f * br + 0.7152f * bg + 0.0722f * bl
            val t = ((la - 0.7f) / 0.28f).coerceIn(0f, 1f); var wt = t * t * (3 - 2 * t)
            if (la < 0.95f && abs(la - lb) > 0.04f + 0.3f * la) wt = 0f   // ghost rejection: frames disagree where A is not clipped, so keep A
            val hr = ar + (br - ar) * wt; val hg = ag + (bg - ag) * wt; val hb = ab + (bl - ab) * wt
            val hl = 0.2126f * hr + 0.7152f * hg + 0.0722f * hb
            val ml = if (hl < 0.8f) hl else 0.8f + 0.2f * (1f - exp(-(hl - 0.8f) * 2f))
            val s = if (hl > 1e-4f) ml / hl else 1f
            pa[i] = (0xFF shl 24) or (e(hr * s) shl 16) or (e(hg * s) shl 8) or e(hb * s)
            if ((x and 3) == 0 && (y and 3) == 0) {
                val v = (ln(1f / s) / ln(2f) / 2f).coerceIn(0f, 1f).times(255).toInt()
                gain[(y shr 2) * gw + (x shr 2)] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        var base = Bitmap.createBitmap(pa, w, h, Bitmap.Config.ARGB_8888)
        if (cm != null) base = colorize(base, cm)
        val deg = degrees(n)
        var gm = Bitmap.createBitmap(gain, gw, gh, Bitmap.Config.ARGB_8888)
        base = rotate(base, deg); gm = rotate(gm, deg)
        if (Build.VERSION.SDK_INT >= 34) runCatching {
            base.setGainmap(Gainmap(gm).apply {
                setRatioMin(1f, 1f, 1f); setRatioMax(4f, 4f, 4f); setGamma(1f, 1f, 1f)
                setEpsilonSdr(0f, 0f, 0f); setEpsilonHdr(0f, 0f, 0f)
                setDisplayRatioForFullHdr(4f); setMinDisplayRatioForHdrTransition(1f)
            })
        }
        return Storage.saveJpeg(ctx, jpeg(base))
    }

    /** Global shift (in pixels) of frame b relative to a, found on a downscaled brightness grid. */
    private fun align(pa: IntArray, pb: IntArray, w: Int, h: Int): Pair<Int, Int> {
        val st = 8; val gw = w / st; val gh = h / st
        if (gw < 32 || gh < 32) return 0 to 0
        fun small(p: IntArray) = FloatArray(gw * gh) { i -> val c = p[(i / gw * st) * w + (i % gw * st)]; 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255) + 1f }
        val a = small(pa); val b = small(pb); val ma = a.average().toFloat(); val mb = b.average().toFloat()
        var best = Float.MAX_VALUE; var bx = 0; var by = 0
        for (dy in -6..6) for (dx in -6..6) {
            var s = 0f; var n = 0
            for (y in 8 until gh - 8) for (x in 8 until gw - 8) { s += abs(a[y * gw + x] / ma - b[(y + dy) * gw + x + dx] / mb); n++ }
            if (s / n < best) { best = s / n; bx = dx; by = dy }
        }
        return bx * st to by * st
    }

    /** True if the saved file really carries an Ultra HDR gain map. */
    fun verifyHdr(ctx: Context, uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        return runCatching { ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 8 })!!.hasGainmap() } }.getOrDefault(false)
    }

    /** Re-encodes the recorded clip with the Look applied through a colour lookup table, then replaces the original. */
    fun bakeVideo(ctx: Context, uri: Uri, cm: ColorMatrix, done: (Uri) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            try {
                val lut = SingleColorLut.createFromCube(Looks.cube(cm, 17))
                val item = EditedMediaItem.Builder(MediaItem.fromUri(uri)).setEffects(Effects(emptyList<AudioProcessor>(), listOf<Effect>(lut))).build()
                val out = File(ctx.cacheDir, "look_${System.currentTimeMillis()}.mp4")
                Transformer.Builder(ctx).addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        Thread {
                            try {
                                val nu = Storage.newVideo(ctx)
                                ctx.contentResolver.openOutputStream(nu)!!.use { o -> out.inputStream().use { it.copyTo(o) } }
                                Storage.done(ctx, nu); ctx.contentResolver.delete(uri, null, null); out.delete(); done(nu)
                            } catch (ex: Exception) { DebugLog.w("bake copy: ${ex.message}"); done(uri) }
                        }.start()
                    }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) { DebugLog.w("bake failed: ${exportException.message}"); done(uri) }
                }).build().start(item, out.absolutePath)
            } catch (ex: Exception) { DebugLog.w("bake setup: ${ex.message}"); done(uri) }
        }
    }
}
