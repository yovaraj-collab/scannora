package com.yovaraj.scannora.data

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Draws marks the same way on screen and in saved files. */
object MarkPainter {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private const val LINE = 1.25f

    @Synchronized
    fun draw(c: Canvas, w: Float, h: Float, marks: List<Mark>) = marks.forEach { draw(c, w, h, it) }

    /** Half width and half height of a text or signature mark on a page of this size, after turning. */
    @Synchronized
    fun half(m: Mark, w: Float, h: Float): PointF {
        val s = min(w, h)
        val p = if (m.type == MarkType.TEXT) {
            text(m, s)
            val lines = m.text.split('\n')
            PointF(lines.maxOf { paint.measureText(it) } / 2f, lines.size * m.size * s * LINE / 2f)
        } else {
            PointF(m.size * s / 2f, m.size * s * m.aspect / 2f)
        }
        return if (m.turn % 2 == 1) PointF(p.y, p.x) else p
    }

    private fun text(m: Mark, s: Float) {
        paint.reset()
        paint.isAntiAlias = true
        paint.color = m.color
        paint.textSize = m.size * s
        paint.typeface = Typeface.SANS_SERIF
    }

    private fun stroke(color: Int, width: Float) {
        paint.reset()
        paint.isAntiAlias = true
        paint.color = color
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
    }

    /** A smooth path through the points. */
    fun path(pts: FloatArray, w: Float, h: Float): Path {
        val path = Path()
        val n = pts.size / 2
        if (n == 0) return path
        path.moveTo(pts[0] * w, pts[1] * h)
        if (n == 1) path.lineTo(pts[0] * w + 0.1f, pts[1] * h)
        for (i in 1 until n) {
            val x = pts[i * 2 - 2] * w
            val y = pts[i * 2 - 1] * h
            path.quadTo(x, y, (x + pts[i * 2] * w) / 2f, (y + pts[i * 2 + 1] * h) / 2f)
        }
        if (n > 1) path.lineTo(pts[n * 2 - 2] * w, pts[n * 2 - 1] * h)
        return path
    }

    private fun draw(c: Canvas, w: Float, h: Float, m: Mark) {
        val s = min(w, h)
        val p = m.pts
        when (m.type) {
            MarkType.PEN -> {
                stroke(m.color, m.size * s)
                c.drawPath(path(p, w, h), paint)
            }
            MarkType.MARKER -> {
                stroke(m.color, m.size * s)
                // Multiply keeps the print under the highlighter black.
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
                paint.strokeCap = Paint.Cap.SQUARE
                c.drawPath(path(p, w, h), paint)
            }
            MarkType.ARROW -> if (p.size >= 4) {
                stroke(m.color, m.size * s)
                val (x0, y0) = p[0] * w to p[1] * h
                val (x1, y1) = p[2] * w to p[3] * h
                c.drawLine(x0, y0, x1, y1, paint)
                val a = atan2(y1 - y0, x1 - x0)
                val l = m.size * s * 5f
                for (d in floatArrayOf(2.6f, -2.6f)) c.drawLine(x1, y1, x1 + l * cos(a + d), y1 + l * sin(a + d), paint)
            }
            MarkType.BOX, MarkType.COVER -> if (p.size >= 4) {
                stroke(m.color, m.size * s)
                if (m.type == MarkType.COVER) paint.style = Paint.Style.FILL
                c.drawRect(min(p[0], p[2]) * w, min(p[1], p[3]) * h, maxOf(p[0], p[2]) * w, maxOf(p[1], p[3]) * h, paint)
            }
            MarkType.TEXT, MarkType.SIGN -> if (p.size >= 2) {
                c.save()
                c.translate(p[0] * w, p[1] * h)
                c.rotate(m.turn * 90f)
                if (m.type == MarkType.TEXT) {
                    text(m, s)
                    val lines = m.text.split('\n')
                    val hw = lines.maxOf { paint.measureText(it) } / 2f
                    val lh = m.size * s * LINE
                    lines.forEachIndexed { i, t -> c.drawText(t, -hw, (i - lines.size / 2f + 0.78f) * lh, paint) }
                } else {
                    val bw = m.size * s
                    val bh = bw * m.aspect
                    c.translate(-bw / 2f, -bh / 2f)
                    if (m.image.isEmpty()) {
                        stroke(m.color, bw * 0.014f)
                        m.strokes.forEach { c.drawPath(path(it, bw, bh), paint) }
                    } else {
                        paint.reset()
                        paint.isAntiAlias = true
                        paint.isFilterBitmap = true
                        Signs.picture(m.image)?.let { c.drawBitmap(it, null, RectF(0f, 0f, bw, bh), paint) }
                    }
                }
                c.restore()
            }
        }
    }
}
