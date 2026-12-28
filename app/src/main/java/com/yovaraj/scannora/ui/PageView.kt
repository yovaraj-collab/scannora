package com.yovaraj.scannora.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.yovaraj.scannora.R
import com.yovaraj.scannora.data.Mark
import com.yovaraj.scannora.data.MarkPainter
import com.yovaraj.scannora.data.MarkType
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Shows one page. Two fingers always zoom and pan. One finger pans, turns the page, draws, or moves
 * a placed text or signature, depending on [tool].
 */
class PageView(c: Context) : View(c) {
    /** What a finger does. Null means look and pan. */
    var tool: MarkType? = null
        set(v) { field = v; if (v != null) select(null) }
    var color = 0xFF0B3FBF.toInt()
    /** Line width as a share of the page's short side. */
    var stroke = 0.005f
    var editing = false
        set(v) { field = v; if (!v) { tool = null; select(null) } }

    var marks: MutableList<Mark> = mutableListOf()
        set(v) { field = v; selected = null; invalidate() }

    var onSwipe: (Int) -> Unit = {}
    /** Called before a change, so it can be undone. */
    var onChange: () -> Unit = {}
    var onEditText: (Mark) -> Unit = {}

    var selected: Mark? = null
        private set

    private var pic: Bitmap? = null
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val m = Matrix()
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    private var live: Mark? = null
    private var pts = ArrayList<Float>()
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var multi = false
    private enum class Grab { NONE, MOVE, SIZE }
    private var grab = Grab.NONE
    private var moved = false
    private var lastTap = 0L

    init {
        // The highlighter's multiply blend needs an off-screen layer that already holds the page.
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun show(b: Bitmap?, keepView: Boolean) {
        pic = b
        if (!keepView) resetView()
        invalidate()
    }

    fun resetView() {
        zoom = 1f
        panX = 0f
        panY = 0f
        invalidate()
    }

    fun select(m: Mark?) {
        selected = m
        invalidate()
    }

    // Page rectangle on screen: left, top, width, height.
    private fun rect(): FloatArray {
        val b = pic ?: return floatArrayOf(0f, 0f, 1f, 1f)
        val pad = 14 * d
        val k = min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height).coerceAtLeast(0.001f) * zoom
        val w = b.width * k
        val h = b.height * k
        return floatArrayOf((width - w) / 2 + panX, (height - h) / 2 + panY, w, h)
    }

    private fun clampPan() {
        val r = rect()
        val mx = max(0f, (r[2] - width) / 2 + 14 * d)
        val my = max(0f, (r[3] - height) / 2 + 14 * d)
        panX = panX.coerceIn(-mx, mx)
        panY = panY.coerceIn(-my, my)
    }

    override fun onDraw(c: Canvas) {
        val b = pic ?: return
        val r = rect()
        m.setScale(r[2] / b.width, r[3] / b.height)
        m.postTranslate(r[0], r[1])
        c.drawBitmap(b, m, paint)
        c.save()
        c.translate(r[0], r[1])
        c.clipRect(0f, 0f, r[2], r[3])
        MarkPainter.draw(c, r[2], r[3], marks)
        live?.let { MarkPainter.draw(c, r[2], r[3], listOf(it)) }
        c.restore()
        selected?.let { frame(c, it, r) }
    }

    private fun box(s: Mark, r: FloatArray): FloatArray {
        val h = MarkPainter.half(s, r[2], r[3])
        val x = r[0] + s.pts[0] * r[2]
        val y = r[1] + s.pts[1] * r[3]
        val pad = 8 * d
        return floatArrayOf(x - h.x - pad, y - h.y - pad, x + h.x + pad, y + h.y + pad)
    }

    private fun frame(c: Canvas, s: Mark, r: FloatArray) {
        val b = box(s, r)
        val blue = 0xFF0878F9.toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f * d
        paint.color = blue
        paint.pathEffect = DashPathEffect(floatArrayOf(6 * d, 4 * d), 0f)
        c.drawRoundRect(b[0], b[1], b[2], b[3], 4 * d, 4 * d, paint)
        paint.pathEffect = null
        paint.style = Paint.Style.FILL
        // Resize at the bottom right, remove at the top left.
        c.drawCircle(b[2], b[3], 11 * d, paint)
        paint.color = context.col(R.color.danger)
        c.drawCircle(b[0], b[1], 11 * d, paint)
        paint.color = -1
        paint.strokeWidth = 2 * d
        val o = 4 * d
        c.drawLine(b[0] - o, b[1] - o, b[0] + o, b[1] + o, paint)
        c.drawLine(b[0] + o, b[1] - o, b[0] - o, b[1] + o, paint)
        c.drawLine(b[2] - o, b[3] - o, b[2] + o, b[3] + o, paint)
    }

    private val pinch = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(g: ScaleGestureDetector): Boolean {
            zoomAt(g.scaleFactor, g.focusX, g.focusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private fun zoomAt(f: Float, x: Float, y: Float) {
        val z = (zoom * f).coerceIn(1f, 6f)
        val k = z / zoom
        zoom = z
        panX = (x - width / 2f) * (1 - k) + panX * k
        panY = (y - height / 2f) * (1 - k) + panY * k
        clampPan()
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (pic == null) return false
        pinch.onTouchEvent(e)
        val r = rect()
        val px = (e.x - r[0]) / r[2]
        val py = (e.y - r[1]) / r[3]
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multi = false
                moved = false
                downX = e.x; downY = e.y
                lastX = e.x; lastY = e.y
                grab = Grab.NONE
                val t = tool
                if (editing && t != null) {
                    pts = arrayListOf(px, py)
                    live = if (t == MarkType.PEN || t == MarkType.MARKER) Mark(t, tint(t), width(t), floatArrayOf(px, py)) else null
                } else if (editing) {
                    touch(e.x, e.y, r)
                }
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger means zoom, so forget the stroke that just started.
                multi = true
                live = null
                grab = Grab.NONE
                lastX = midX(e); lastY = midY(e)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (multi) {
                    if (e.pointerCount > 1 && lastX.isNaN()) {
                        lastX = midX(e); lastY = midY(e)
                    } else if (e.pointerCount > 1) {
                        panX += midX(e) - lastX
                        panY += midY(e) - lastY
                        lastX = midX(e); lastY = midY(e)
                        clampPan()
                    }
                } else {
                    if (!moved && hypot(e.x - downX, e.y - downY) < 5 * d) return true
                    if (!moved && grab != Grab.NONE) onChange()
                    moved = true
                    one(e, r, px, py)
                }
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> { lastX = Float.NaN }
            MotionEvent.ACTION_UP -> {
                if (!multi) up(e, px, py)
                live = null
                grab = Grab.NONE
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { live = null; grab = Grab.NONE; invalidate() }
        }
        return true
    }

    private fun midX(e: MotionEvent) = if (e.pointerCount > 1) (e.getX(0) + e.getX(1)) / 2 else e.x
    private fun midY(e: MotionEvent) = if (e.pointerCount > 1) (e.getY(0) + e.getY(1)) / 2 else e.y

    private fun tint(t: MarkType) = when (t) {
        MarkType.COVER -> -1
        else -> color
    }

    private fun width(t: MarkType) = if (t == MarkType.MARKER) 0.028f else stroke

    /** Pick up, resize or remove a placed item. */
    private fun touch(x: Float, y: Float, r: FloatArray) {
        selected?.let { s ->
            val b = box(s, r)
            if (hypot(x - b[0], y - b[1]) < 24 * d) {
                onChange()
                marks.remove(s)
                select(null)
                return
            }
            if (hypot(x - b[2], y - b[3]) < 26 * d) { grab = Grab.SIZE; return }
        }
        val hit = marks.lastOrNull { m ->
            (m.type == MarkType.TEXT || m.type == MarkType.SIGN) && box(m, r).let { x in it[0]..it[2] && y in it[1]..it[3] }
        }
        val now = System.currentTimeMillis()
        if (hit != null && hit === selected && hit.type == MarkType.TEXT && now - lastTap < 350) onEditText(hit)
        lastTap = now
        select(hit)
        if (hit != null) grab = Grab.MOVE
    }

    private fun one(e: MotionEvent, r: FloatArray, px: Float, py: Float) {
        val t = tool
        val s = selected
        when {
            editing && t != null -> when (t) {
                MarkType.PEN, MarkType.MARKER -> {
                    for (i in 0 until e.historySize) {
                        pts += (e.getHistoricalX(i) - r[0]) / r[2]
                        pts += (e.getHistoricalY(i) - r[1]) / r[3]
                    }
                    pts += px
                    pts += py
                    live = Mark(t, tint(t), width(t), pts.toFloatArray())
                }
                MarkType.ARROW, MarkType.BOX, MarkType.COVER -> live = Mark(t, tint(t), width(t), floatArrayOf(pts[0], pts[1], px, py))
                else -> Unit
            }
            grab == Grab.MOVE && s != null -> {
                s.pts[0] = (s.pts[0] + (e.x - lastX) / r[2]).coerceIn(0f, 1f)
                s.pts[1] = (s.pts[1] + (e.y - lastY) / r[3]).coerceIn(0f, 1f)
            }
            grab == Grab.SIZE && s != null -> {
                val cx = r[0] + s.pts[0] * r[2]
                val cy = r[1] + s.pts[1] * r[3]
                val was = hypot(lastX - cx, lastY - cy).coerceAtLeast(1f)
                val now = hypot(e.x - cx, e.y - cy)
                val range = if (s.type == MarkType.TEXT) 0.01f..0.3f else 0.05f..1.2f
                s.size = (s.size * now / was).coerceIn(range)
            }
            zoom > 1.01f -> {
                panX += e.x - lastX
                panY += e.y - lastY
                clampPan()
            }
        }
        lastX = e.x
        lastY = e.y
    }

    private fun up(e: MotionEvent, px: Float, py: Float) {
        val made = live
        when {
            made != null -> {
                onChange()
                marks.add(made)
            }
            !editing && moved && zoom <= 1.01f && abs(e.x - downX) > 60 * d && abs(e.x - downX) > 1.5f * abs(e.y - downY) ->
                onSwipe(if (e.x < downX) 1 else -1)
            !editing && !moved -> {
                val now = System.currentTimeMillis()
                if (now - lastTap < 300) { if (zoom > 1.01f) resetView() else zoomAt(2.5f, e.x, e.y); lastTap = 0 } else lastTap = now
                performClick()
            }
        }
    }

    /** Page coordinates of the middle of what is on screen, for placing new items in view. */
    fun centre(): FloatArray {
        val r = rect()
        return floatArrayOf(((width / 2f - r[0]) / r[2]).coerceIn(0.1f, 0.9f), ((height / 2f - r[1]) / r[3]).coerceIn(0.1f, 0.9f))
    }
}
