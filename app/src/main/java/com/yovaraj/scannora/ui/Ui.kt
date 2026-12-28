package com.yovaraj.scannora.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.yovaraj.scannora.R
import java.io.File
import java.util.concurrent.Executors

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(v: Number): Int = (v.toFloat() * resources.displayMetrics.density + 0.5f).toInt()
fun Context.col(@ColorRes c: Int): Int = getColor(c)
fun Context.toast(@StringRes s: Int, long: Boolean = false) = toast(getString(s), long)
fun Context.toast(s: String, long: Boolean = false) =
    Toast.makeText(this, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

fun lin(w: Int, h: Int, weight: Float = 0f, block: LinearLayout.LayoutParams.() -> Unit = {}) =
    LinearLayout.LayoutParams(w, h, weight).apply(block)

fun fr(w: Int, h: Int, gravity: Int = Gravity.NO_GRAVITY, block: FrameLayout.LayoutParams.() -> Unit = {}) =
    FrameLayout.LayoutParams(w, h, gravity).apply(block)

fun Context.row(block: LinearLayout.() -> Unit = {}) = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    block()
}

fun Context.column(block: LinearLayout.() -> Unit = {}) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    block()
}

fun Context.label(s: CharSequence, size: Float = 15f, color: Int = col(R.color.ink), bold: Boolean = false) = TextView(this).apply {
    text = s
    textSize = size
    setTextColor(color)
    if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun Context.round(color: Int, radius: Number, stroke: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
    if (stroke != 0) setStroke(dp(1), stroke)
}

fun Context.pressable(color: Int, radius: Number, stroke: Int = 0): RippleDrawable {
    val base = round(color, radius, stroke)
    return RippleDrawable(ColorStateList.valueOf(0x33808FA8), base, round(Color.BLACK, radius))
}

fun Context.icon(@DrawableRes d: Int, tint: Int = col(R.color.ink)) = ImageView(this).apply {
    setImageResource(d)
    imageTintList = ColorStateList.valueOf(tint)
}

/** A 48dp icon button with a spoken label. */
fun Context.iconButton(@DrawableRes d: Int, @StringRes desc: Int, tint: Int = col(R.color.ink), click: (View) -> Unit) = icon(d, tint).apply {
    contentDescription = getString(desc)
    tooltipText = contentDescription
    scaleType = ImageView.ScaleType.FIT_CENTER
    setPadding(dp(12), dp(12), dp(12), dp(12))
    background = pressable(Color.TRANSPARENT, 24)
    setOnClickListener(click)
    layoutParams = lin(dp(48), dp(48))
}

/** Icon over a small caption, used in the bottom bars. */
fun Context.tool(@DrawableRes d: Int, @StringRes name: Int, tint: Int = col(R.color.ink), click: (View) -> Unit) = column {
    gravity = Gravity.CENTER
    background = pressable(Color.TRANSPARENT, 12)
    setPadding(dp(4), dp(8), dp(4), dp(8))
    minimumWidth = dp(68)
    isClickable = true
    addView(icon(d, tint), lin(dp(26), dp(26)))
    addView(label(getString(name), 12f, tint).apply { maxLines = 1; gravity = Gravity.CENTER }, lin(WRAP, WRAP) { topMargin = dp(4) })
    setOnClickListener(click)
}

fun Context.button(@StringRes name: Int, primary: Boolean = true, @DrawableRes ic: Int = 0, click: () -> Unit) = row {
    gravity = Gravity.CENTER
    val fg = if (primary) Color.WHITE else col(R.color.accent)
    background = if (primary) pressable(0xFF0669DB.toInt(), 24) else pressable(col(R.color.accent_soft), 24)
    minimumHeight = dp(48)
    setPadding(dp(20), 0, dp(20), 0)
    if (ic != 0) addView(icon(ic, fg), lin(dp(20), dp(20)) { marginEnd = dp(8) })
    addView(label(getString(name), 15f, fg, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
    contentDescription = getString(name)
    setOnClickListener { click() }
}

fun Context.chip(name: String, on: Boolean, click: () -> Unit) = label(
    name, 14f, if (on) Color.WHITE else col(R.color.ink), on,
).apply {
    background = if (on) pressable(0xFF0669DB.toInt(), 20) else pressable(col(R.color.card), 20, col(R.color.line))
    gravity = Gravity.CENTER
    minHeight = dp(40)
    setPadding(dp(16), 0, dp(16), 0)
    isSelected = on
    setOnClickListener { click() }
}

/** A row of choices. Calls [pick] and repaints itself when tapped. */
fun <T> Context.choices(items: List<Pair<T, String>>, current: T, pick: (T) -> Unit): View {
    val box = FlowLayout(this, dp(8))
    fun fill(sel: T) {
        box.removeAllViews()
        items.forEach { (v, n) -> box.addView(chip(n, v == sel) { fill(v); pick(v) }) }
    }
    fill(current)
    return box
}

/** Puts children side by side and wraps to a new line when full. */
class FlowLayout(c: Context, private val gap: Int) : ViewGroup(c) {
    override fun onMeasure(ws: Int, hs: Int) {
        val max = if (MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(ws)
        val h = place(max, false)
        setMeasuredDimension(if (max == Int.MAX_VALUE) suggestedMinimumWidth else max, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        place(r - l, true)
    }

    private fun place(max: Int, lay: Boolean): Int {
        var x = 0
        var y = 0
        var line = 0
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            if (!lay) {
                v.measure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            }
            if (x > 0 && x + v.measuredWidth > max) {
                x = 0
                y += line + gap
                line = 0
            }
            if (lay) {
                val left = if (rtl) max - x - v.measuredWidth else x
                v.layout(left, y, left + v.measuredWidth, y + v.measuredHeight)
            }
            x += v.measuredWidth + gap
            line = maxOf(line, v.measuredHeight)
        }
        return y + line
    }
}

fun Context.slider(@DrawableRes ic: Int, name: String, min: Int, max: Int, value: Int, show: (Int) -> String = { it.toString() }, change: (Int, Boolean) -> Unit): View {
    val num = label(show(value), 13f, col(R.color.soft)).apply { gravity = Gravity.END }
    return row {
        minimumHeight = dp(48)
        addView(icon(ic, col(R.color.soft)), lin(dp(22), dp(22)))
        addView(label(name, 14f), lin(dp(88), WRAP) { marginStart = dp(10) })
        addView(SeekBar(context).apply {
            this.max = max - min
            progress = value - min
            contentDescription = name
            progressTintList = ColorStateList.valueOf(col(R.color.accent))
            thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                    num.text = show(p + min)
                    if (user) change(p + min, false)
                }
                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = change(s.progress + min, true)
            })
        }, lin(0, WRAP, 1f))
        addView(num, lin(dp(44), WRAP))
    }
}

/** A panel that slides up from the bottom. */
fun Activity.sheet(title: String, fill: LinearLayout.(Dialog) -> Unit): Dialog {
    val d = Dialog(this)
    val body = column {
        setPadding(dp(20), dp(20), dp(20), dp(20))
        background = GradientDrawable().apply {
            setColor(col(R.color.card))
            val r = dp(24).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        addView(label(title, 20f, bold = true), lin(MATCH, WRAP) { bottomMargin = dp(12) })
        fill(d)
    }
    d.setContentView(ScrollView(this).apply { isFillViewport = false; addView(body) })
    ViewCompat.setOnApplyWindowInsetsListener(body) { v, i ->
        v.setPadding(dp(20), dp(20), dp(20), dp(20) + i.getInsets(WindowInsetsCompat.Type.systemBars()).bottom)
        i
    }
    d.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setLayout(MATCH, WRAP)
        setGravity(Gravity.BOTTOM)
        setWindowAnimations(android.R.style.Animation_InputMethod)
        setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
    if (!isFinishing) d.show()
    return d
}

fun Context.field(value: String, hint: String) = EditText(this).apply {
    setText(value)
    this.hint = hint
    setTextColor(col(R.color.ink))
    setHintTextColor(col(R.color.soft))
    textSize = 16f
    background = round(col(R.color.bg), 12, col(R.color.line))
    setPadding(dp(14), 0, dp(14), 0)
    // The view's own minimum: single-line mode clears the text one.
    minimumHeight = dp(48)
    isSingleLine = true
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
}

fun Activity.ask(@StringRes title: Int, value: String, @StringRes ok: Int, multi: Boolean = false, done: (String) -> Unit) {
    sheet(getString(title)) { d ->
        val f = field(value, getString(title))
        if (multi) {
            f.isSingleLine = false
            f.inputType = f.inputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            f.maxLines = 5
        }
        f.setSelection(f.text.length)
        addView(f, lin(MATCH, WRAP))
        addView(button(ok) { done(f.text.toString().trim()); d.dismiss() }, lin(MATCH, WRAP) { topMargin = dp(16) })
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        f.requestFocus()
    }
}

fun Activity.confirm(title: String, message: String, @StringRes yes: Int, done: () -> Unit) {
    AlertDialog.Builder(this).setTitle(title).setMessage(message)
        .setPositiveButton(yes) { _, _ -> done() }
        .setNegativeButton(R.string.cancel, null).show()
}

fun menu(at: View, vararg items: Pair<Int, () -> Unit>) {
    PopupMenu(at.context, at).apply {
        items.forEachIndexed { i, (s, _) -> menu.add(0, i, i, s) }
        setOnMenuItemClickListener { items[it.itemId].second(); true }
        show()
    }
}

/** Shared page set-up: edge-to-edge drawing with safe padding. */
abstract class Screen : ComponentActivity() {
    protected fun show(root: View, pad: Boolean = true) {
        enableEdgeToEdge()
        setContentView(root)
        if (pad) ViewCompat.setOnApplyWindowInsetsListener(root) { v, i ->
            val b = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            i
        }
    }

    protected fun bar(title: View, vararg actions: View) = row {
        setPadding(dp(4), dp(4), dp(4), dp(4))
        addView(iconButton(R.drawable.ic_back, R.string.back) { onBackPressedDispatcher.onBackPressed() })
        addView(title, lin(0, WRAP, 1f) { marginStart = dp(4) })
        actions.forEach { addView(it) }
    }
}

/** Loads small pictures off the main thread and remembers them. */
object Thumbs {
    private val pool = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, v: Bitmap) = v.byteCount / 1024
    }

    fun load(into: ImageView, f: File?, width: Int) {
        val key = f?.path
        into.tag = key
        if (f == null || key == null) return into.setImageDrawable(null)
        cache.get(key)?.let { return into.setImageBitmap(it) }
        pool.execute {
            val b = decode(f, width) ?: return@execute
            cache.put(key, b)
            into.post { if (into.tag == key) into.setImageBitmap(b) }
        }
    }

    fun decode(f: File, width: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth <= 0) return null
        o.inJustDecodeBounds = false
        o.inSampleSize = 1
        while (o.outWidth / (o.inSampleSize * 2) >= width) o.inSampleSize *= 2
        return BitmapFactory.decodeFile(f.path, o)
    }
}
