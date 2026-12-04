package com.zenith.camera

import android.graphics.Color
import android.graphics.ColorMatrix
import kotlin.math.abs

/** Colour Looks as one 4x5 colour matrix, so preview, photos and the video LUT all match. */
object Looks {
    val names = listOf("Off", "Natural", "S-Cine", "Nikon", "Lumix", "Cinematic", "B&W", "Golden")
    class Params(var look: Int = 0, var intensity: Float = 1f, var r: Float = 0f, var g: Float = 0f, var b: Float = 0f)

    // saturation, contrast, gain r/g/b, offset r/g/b
    private val presets = arrayOf(
        floatArrayOf(),
        floatArrayOf(1f, 1f, 1f, 1f, 1f, 0f, 0f, 0f),                          // Natural: untouched
        floatArrayOf(0.97f, 1.04f, 1.02f, 1f, 0.98f, 4f, 3f, 4f),              // S-Cine inspired: soft, lifted blacks, gentle warmth
        floatArrayOf(1.12f, 1.10f, 1.03f, 1.01f, 0.98f, 0f, 0f, 0f),           // Nikon inspired: rich, saturated
        floatArrayOf(1.05f, 1.12f, 0.99f, 1f, 1.03f, -3f, 0f, 4f),             // Lumix inspired: punchy, slightly cool
        floatArrayOf(0.90f, 1.20f, 1.06f, 0.99f, 0.94f, -6f, 0f, 10f),         // Cinematic: teal/orange
        floatArrayOf(0f, 1.15f, 1f, 1f, 1f, 0f, 0f, 0f),                         // Black and white
        floatArrayOf(1.10f, 1.05f, 1.08f, 1.0f, 0.88f, 6f, 2f, -4f))            // Golden hour

    fun matrix(p: Params): ColorMatrix? {
        if (p.look <= 1 && abs(p.r) < 0.01f && abs(p.g) < 0.01f && abs(p.b) < 0.01f) return null
        val m = ColorMatrix()
        if (p.look > 1) {
            val v = presets[p.look]; val o = 128f * (1 - v[1])
            m.postConcat(ColorMatrix().apply { setSaturation(v[0]) })
            m.postConcat(ColorMatrix(floatArrayOf(v[1], 0f, 0f, 0f, o, 0f, v[1], 0f, 0f, o, 0f, 0f, v[1], 0f, o, 0f, 0f, 0f, 1f, 0f)))
            m.postConcat(ColorMatrix(floatArrayOf(v[2], 0f, 0f, 0f, v[5], 0f, v[3], 0f, 0f, v[6], 0f, 0f, v[4], 0f, v[7], 0f, 0f, 0f, 1f, 0f)))
            val a = m.array; val id = ColorMatrix().array
            for (i in 0 until 20) a[i] = id[i] + (a[i] - id[i]) * p.intensity
            m.set(a)
        }
        m.postConcat(ColorMatrix(floatArrayOf(1 + 1f * p.r, 0f, 0f, 0f, 0f, 0f, 1 + 1f * p.g, 0f, 0f, 0f, 0f, 0f, 1 + 1f * p.b, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
        return m
    }

    /** 3D lookup cube [r][g][b] of ARGB colours, for the video effect. */
    fun cube(cm: ColorMatrix, n: Int): Array<Array<IntArray>> {
        val a = cm.array
        fun ch(i: Int, r: Float, g: Float, b: Float) = (a[i * 5] * r + a[i * 5 + 1] * g + a[i * 5 + 2] * b + a[i * 5 + 4]).coerceIn(0f, 255f).toInt()
        return Array(n) { ri -> Array(n) { gi -> IntArray(n) { bi ->
            val r = ri * 255f / (n - 1); val g = gi * 255f / (n - 1); val b = bi * 255f / (n - 1)
            Color.rgb(ch(0, r, g, b), ch(1, r, g, b), ch(2, r, g, b))
        } } }
    }

    private fun k(l: Lens) = Prefs.key(l)
    fun load(l: Lens) = Params(Prefs.int("lk_${k(l)}", 0), Prefs.int("li_${k(l)}", 100) / 100f, Prefs.int("lr_${k(l)}", 0) / 100f, Prefs.int("lg_${k(l)}", 0) / 100f, Prefs.int("lb_${k(l)}", 0) / 100f)
    fun save(l: Lens, p: Params) {
        Prefs.put("lk_${k(l)}", p.look); Prefs.put("li_${k(l)}", (p.intensity * 100).toInt())
        Prefs.put("lr_${k(l)}", (p.r * 100).toInt()); Prefs.put("lg_${k(l)}", (p.g * 100).toInt()); Prefs.put("lb_${k(l)}", (p.b * 100).toInt())
    }
}
