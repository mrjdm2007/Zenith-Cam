package com.zenith.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Composition guides: 0 off, 1 thirds, 2 phi grid, 3 Fibonacci (golden) spiral that adapts to the frame. */
class GridView(c: Context) : View(c) {
    var style = 0; set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; strokeWidth = 2f }
    private val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFB300.toInt(); strokeWidth = 3f; setStyle(Paint.Style.STROKE) }
    private val phi = 1.618f

    override fun onDraw(cv: Canvas) {
        when (style) {
            1, 2 -> {
                val f = if (style == 1) floatArrayOf(1 / 3f, 2 / 3f) else floatArrayOf(0.382f, 0.618f)
                f.forEach { cv.drawLine(width * it, 0f, width * it, height.toFloat(), p); cv.drawLine(0f, height * it, width.toFloat(), height * it, p) }
            }
            3 -> {
                val portrait = height > width
                val long = if (portrait) minOf(height.toFloat(), width * phi) else minOf(width.toFloat(), height * phi); val short = long / phi
                cv.save()
                if (portrait) { cv.translate((width - short) / 2f, (height - long) / 2f + long); cv.rotate(-90f) } else cv.translate((width - long) / 2f, (height - short) / 2f)
                spiral(cv, long, short); cv.restore()
            }
        }
    }

    private fun arc(cv: Canvas, cx: Float, cy: Float, s: Float, start: Float) = cv.drawArc(RectF(cx - s, cy - s, cx + s, cy + s), start, 90f, false, sp)

    /** Quarter-circle arcs through successively smaller squares (left, top, right, bottom). */
    private fun spiral(cv: Canvas, w0: Float, h0: Float) {
        var l = 0f; var t = 0f; var r = w0; var b = h0
        for (i in 0 until 9) {
            val w = r - l; val h = b - t; val s = minOf(w, h); if (s < 6f) break
            when (i % 4) {
                0 -> { arc(cv, l + s, b, s, 180f); if (w >= h) l += s else b -= s }
                1 -> { arc(cv, l, t + s, s, 270f); if (h >= w) t += s else l += s }
                2 -> { arc(cv, r - s, t, s, 0f); if (w >= h) r -= s else t += s }
                else -> { arc(cv, r, b - s, s, 90f); if (h >= w) b -= s else r -= s }
            }
        }
    }
}
