package com.zenith.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** Composition guides: 0 off, 1 thirds, 2 phi (golden-ratio) grid. */
class GridView(c: Context) : View(c) {
    var style = 0; set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; strokeWidth = 2f }
    override fun onDraw(cv: Canvas) {
        if (style == 0) return
        val f = if (style == 1) floatArrayOf(1 / 3f, 2 / 3f) else floatArrayOf(0.382f, 0.618f)
        f.forEach { cv.drawLine(width * it, 0f, width * it, height.toFloat(), p); cv.drawLine(0f, height * it, width.toFloat(), height * it, p) }
    }
}
