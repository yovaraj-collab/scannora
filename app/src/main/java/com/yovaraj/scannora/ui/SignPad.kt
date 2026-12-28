package com.yovaraj.scannora.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import com.yovaraj.scannora.data.Mark
import com.yovaraj.scannora.data.MarkPainter
import com.yovaraj.scannora.data.MarkType

/** A pad to sign on with a finger or stylus. */
class SignPad(c: Context) : View(c) {
    private val strokes = ArrayList<ArrayList<Float>>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3.5f * resources.displayMetrics.density
        color = 0xFF082653.toInt()
    }
    private val base = Paint().apply { color = 0x33082653; strokeWidth = resources.displayMetrics.density }

    val isEmpty get() = strokes.sumOf { it.size } < 8

    fun clear() {
        strokes.clear()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        c.drawLine(width * 0.08f, height * 0.75f, width * 0.92f, height * 0.75f, base)
        strokes.forEach { c.drawPath(MarkPainter.path(it.toFloatArray(), 1f, 1f), paint) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                strokes += arrayListOf(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> strokes.lastOrNull()?.let { s ->
                for (i in 0 until e.historySize) { s += e.getHistoricalX(i); s += e.getHistoricalY(i) }
                s += e.x
                s += e.y
            }
        }
        invalidate()
        return true
    }

    /** The signature trimmed to its own box, so it can be placed at any size. */
    fun toMark(): Mark {
        val xs = strokes.flatMap { s -> s.filterIndexed { i, _ -> i % 2 == 0 } }
        val ys = strokes.flatMap { s -> s.filterIndexed { i, _ -> i % 2 == 1 } }
        val x0 = xs.min()
        val y0 = ys.min()
        val w = (xs.max() - x0).coerceAtLeast(8f)
        val h = (ys.max() - y0).coerceAtLeast(8f)
        return Mark(
            MarkType.SIGN, 0xFF082653.toInt(), 0.3f, floatArrayOf(0.5f, 0.5f),
            strokes = strokes.map { s -> FloatArray(s.size) { i -> if (i % 2 == 0) (s[i] - x0) / w else (s[i] - y0) / h } },
            aspect = (h / w).coerceIn(0.05f, 4f),
        )
    }
}
