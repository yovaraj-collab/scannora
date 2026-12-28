package com.yovaraj.scannora.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import com.yovaraj.scannora.R
import kotlin.math.hypot
import kotlin.math.min

/** Drag corners, or whole sides, over the original photo. A magnifier shows the spot under the finger. */
class CropView(c: Context) : View(c) {
    var photo: Bitmap? = null
        set(v) { field = v; layoutPhoto(); invalidate() }

    /** Corners in 0..1, clockwise from the top left. */
    var quad = FULL.copyOf()
        set(v) { field = v.copyOf(); invalidate() }

    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val path = Path()
    private val m = Matrix()
    private var left = 0f
    private var top = 0f
    private var k = 1f

    /** 0..3 corners, 4..7 sides, -1 none. */
    private var grab = -1
    private var lastX = 0f
    private var lastY = 0f

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = layoutPhoto()

    private fun layoutPhoto() {
        val b = photo ?: return
        val pad = 28 * d
        k = min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height)
        left = (width - b.width * k) / 2
        top = (height - b.height * k) / 2
    }

    private fun sx(x: Float) = left + x * k * photo!!.width
    private fun sy(y: Float) = top + y * k * photo!!.height

    private fun handle(i: Int): Pair<Float, Float> {
        if (i < 4) return sx(quad[i * 2]) to sy(quad[i * 2 + 1])
        val (ax, ay) = handle(i - 4)
        val (bx, by) = handle((i - 3) % 4)
        return (ax + bx) / 2 to (ay + by) / 2
    }

    override fun onDraw(c: Canvas) {
        val b = photo ?: return
        m.setScale(k, k)
        m.postTranslate(left, top)
        paint.style = Paint.Style.FILL
        paint.color = -1
        c.drawBitmap(b, m, paint)
        // Shade everything outside the page.
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(left, top, left + b.width * k, top + b.height * k, Path.Direction.CW)
        outline(path)
        paint.color = 0x99000000.toInt()
        c.drawPath(path, paint)
        path.reset()
        path.fillType = Path.FillType.WINDING
        outline(path)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f * d
        paint.color = context.col(R.color.cyan)
        c.drawPath(path, paint)
        for (i in 0..7) {
            val (x, y) = handle(i)
            val r = (if (i < 4) 11 else 7) * d
            paint.style = Paint.Style.FILL
            paint.color = -1
            c.drawCircle(x, y, r, paint)
            paint.style = Paint.Style.STROKE
            paint.color = 0xFF0878F9.toInt()
            c.drawCircle(x, y, r, paint)
        }
        if (grab in 0..3) lens(c, b)
    }

    private fun outline(p: Path) {
        p.moveTo(sx(quad[0]), sy(quad[1]))
        for (i in 1..3) p.lineTo(sx(quad[i * 2]), sy(quad[i * 2 + 1]))
        p.close()
    }

    private fun lens(c: Canvas, b: Bitmap) {
        val r = 58 * d
        val zoom = 2.6f
        val (x, y) = handle(grab)
        val cx = if (x < width / 2f) width - r - 12 * d else r + 12 * d
        val cy = r + 12 * d
        c.save()
        path.reset()
        path.addCircle(cx, cy, r, Path.Direction.CW)
        c.clipPath(path)
        c.drawColor(0xFF000000.toInt())
        m.setScale(k * zoom, k * zoom)
        m.postTranslate(cx - (x - left) * zoom, cy - (y - top) * zoom)
        paint.style = Paint.Style.FILL
        c.drawBitmap(b, m, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * d
        paint.color = context.col(R.color.cyan)
        for (n in intArrayOf((grab + 1) % 4, (grab + 3) % 4)) {
            val (ox, oy) = handle(n)
            c.drawLine(cx, cy, cx + (ox - x) * zoom, cy + (oy - y) * zoom, paint)
        }
        c.restore()
        paint.color = -1
        c.drawCircle(cx, cy, r, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = photo ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                grab = (0..7).map { i -> handle(i).let { (x, y) -> i to hypot(x - e.x, y - e.y) - if (i < 4) 10 * d else 0f } }
                    .filter { it.second < 40 * d }.minByOrNull { it.second }?.first ?: -1
                lastX = e.x
                lastY = e.y
                invalidate()
                return grab >= 0
            }
            MotionEvent.ACTION_MOVE -> if (grab >= 0) {
                val dx = (e.x - lastX) / (k * b.width)
                val dy = (e.y - lastY) / (k * b.height)
                lastX = e.x
                lastY = e.y
                val q = quad.copyOf()
                for (i in if (grab < 4) intArrayOf(grab) else intArrayOf(grab - 4, (grab - 3) % 4)) {
                    q[i * 2] = (q[i * 2] + dx).coerceIn(0f, 1f)
                    q[i * 2 + 1] = (q[i * 2 + 1] + dy).coerceIn(0f, 1f)
                }
                if (convex(q)) quad = q
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                grab = -1
                invalidate()
            }
        }
        return true
    }

    private fun convex(q: FloatArray): Boolean = (0..3).all { i ->
        val a = i * 2
        val b = (i + 1) % 4 * 2
        val n = (i + 2) % 4 * 2
        (q[b] - q[a]) * (q[n + 1] - q[b + 1]) - (q[b + 1] - q[a + 1]) * (q[n] - q[b]) > 0.0015f
    }

    companion object {
        val FULL = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
    }
}
