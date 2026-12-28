package com.yovaraj.scannora.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.widget.FrameLayout
import com.yovaraj.scannora.R

/** Holds the camera picture at 3:4, as large as fits. */
class CameraBox(c: Context) : FrameLayout(c) {
    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws)
        val h = MeasureSpec.getSize(hs)
        val bw = minOf(w, h * 3 / 4)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(bw, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(bw * 4 / 3, MeasureSpec.EXACTLY),
        )
    }
}

/** Everything drawn over the camera picture: page outline, grid, level and focus ring. */
class Finder(c: Context) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val dashes = DashPathEffect(floatArrayOf(10f, 7f).map { it * resources.displayMetrics.density }.toFloatArray(), 0f)
    private val cyan = c.col(R.color.cyan)
    private val orange = c.col(R.color.orange)
    private val green = 0xFF35D07F.toInt()

    var grid = false
        set(v) { field = v; invalidate() }

    /** Show where to hold an ID card. */
    var card = false
        set(v) { field = v; invalidate() }

    /** Page corners in 0..1, or null. */
    private var quad: FloatArray? = null
    private var progress = 0f
    private var done = false

    /** Sideways tilt, -1..1 on each axis. Null hides the level. */
    private var tilt: FloatArray? = null
    private var levelOk = false

    private var fx = 0f
    private var fy = 0f
    private var focus = 0

    fun page(q: FloatArray?, progress: Float, done: Boolean) {
        quad = q
        this.progress = progress
        this.done = done
        invalidate()
    }

    fun level(x: Float, y: Float, ok: Boolean) {
        tilt = floatArrayOf(x, y)
        levelOk = ok
        invalidate()
    }

    fun hideLevel() {
        tilt = null
        invalidate()
    }

    /** [state]: 0 hidden, 1 focusing, 2 locked, 3 failed. */
    fun focus(x: Float, y: Float, state: Int) {
        fx = x
        fy = y
        focus = state
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val d = resources.displayMetrics.density
        if (grid) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = d
            paint.color = 0x80FFFFFF.toInt()
            for (i in 1..2) {
                c.drawLine(w * i / 3, 0f, w * i / 3, h, paint)
                c.drawLine(0f, h * i / 3, w, h * i / 3, paint)
            }
        }
        if (card && quad == null) {
            val cw = w * 0.72f / 2
            val ch = cw * 53.98f / 85.6f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.5f * d
            paint.color = 0xCCFFFFFF.toInt()
            paint.pathEffect = dashes
            c.drawRoundRect(w / 2 - cw, h / 2 - ch, w / 2 + cw, h / 2 + ch, 12 * d, 12 * d, paint)
            paint.pathEffect = null
        }
        quad?.let { q ->
            path.reset()
            path.moveTo(q[0] * w, q[1] * h)
            for (i in 1..3) path.lineTo(q[i * 2] * w, q[i * 2 + 1] * h)
            path.close()
            val tint = if (done) green else cyan
            paint.style = Paint.Style.FILL
            paint.color = (tint and 0xFFFFFF) or ((0x26 + (0x40 * progress).toInt()) shl 24)
            c.drawPath(path, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = 3f * d
            paint.color = tint
            c.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            for (i in 0..3) c.drawCircle(q[i * 2] * w, q[i * 2 + 1] * h, 6 * d, paint)
        }
        tilt?.let { t ->
            val r = 30 * d
            val cx = w / 2
            val cy = h / 2
            val tint = if (levelOk) green else orange
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * d
            paint.color = 0x99000000.toInt()
            c.drawCircle(cx, cy, r + d, paint)
            paint.color = tint
            c.drawCircle(cx, cy, r, paint)
            c.drawCircle(cx, cy, 9 * d, paint)
            // Full deflection at about 20 degrees.
            var dx = t[0] * 3f * r
            var dy = t[1] * 3f * r
            val l = kotlin.math.hypot(dx, dy)
            if (l > r) { dx *= r / l; dy *= r / l }
            paint.style = Paint.Style.FILL
            c.drawCircle(cx + dx, cy + dy, 7 * d, paint)
        }
        if (focus > 0) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * d
            paint.color = when (focus) { 1 -> Color.WHITE; 2 -> green; else -> orange }
            c.drawRoundRect(fx - 26 * d, fy - 26 * d, fx + 26 * d, fy + 26 * d, 10 * d, 10 * d, paint)
        }
    }
}
