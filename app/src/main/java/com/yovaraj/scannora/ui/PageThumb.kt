package com.yovaraj.scannora.ui

import android.content.Context
import android.graphics.Canvas
import android.widget.ImageView
import com.yovaraj.scannora.data.Mark
import com.yovaraj.scannora.data.MarkPainter

/** A small page picture with its marks on top. */
class PageThumb(c: Context) : ImageView(c) {
    var marks: List<Mark> = emptyList()

    init {
        scaleType = ScaleType.FIT_CENTER
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val d = drawable ?: return
        if (marks.isEmpty() || d.intrinsicWidth <= 0) return
        c.save()
        c.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        c.concat(imageMatrix)
        c.clipRect(0, 0, d.intrinsicWidth, d.intrinsicHeight)
        MarkPainter.draw(c, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat(), marks)
        c.restore()
    }
}
