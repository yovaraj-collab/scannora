package com.yovaraj.scannora.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.yovaraj.scannora.R
import com.yovaraj.scannora.core.Native
import com.yovaraj.scannora.data.Doc
import com.yovaraj.scannora.data.Filter
import com.yovaraj.scannora.data.Importer
import com.yovaraj.scannora.data.Mark
import com.yovaraj.scannora.data.MarkType
import com.yovaraj.scannora.data.Page
import com.yovaraj.scannora.data.Prefs
import com.yovaraj.scannora.data.Signs
import com.yovaraj.scannora.data.Store
import java.io.File
import java.util.concurrent.Executors

/** One page at a time: crop, clean up, draw, sign, retake. */
class EditActivity : Screen() {
    private lateinit var doc: Doc
    private lateinit var page: Page
    private lateinit var view: PageView
    private lateinit var crop: CropView
    private lateinit var title: TextView
    private lateinit var panel: LinearLayout
    private lateinit var busy: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private var loaded: String? = null
    private var cropRun = 0
    private var sidesWere: List<Pair<FloatArray?, Int>>? = null

    private enum class Mode { VIEW, CROP, LOOK, DRAW }
    private var mode = Mode.VIEW
    private val undo = ArrayDeque<List<Mark>>()
    private val observer = { refresh() }
    private var pending = false
    private val pickSignature = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) pictureSignature(it) }
    private val apply = Runnable { pending = false; Store.edited(doc, page, reread = false) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        doc = Store.doc(intent.getStringExtra(ScanActivity.DOC)) ?: return finish()
        page = doc.page(state?.getString(ScanActivity.PAGE) ?: intent.getStringExtra(ScanActivity.PAGE)) ?: return finish()
        title = label("", 17f, bold = true)
        view = PageView(this).apply {
            onSwipe = { turn(it) }
            onChange = { remember() }
            onEditText = { m -> ask(R.string.edit_text, m.text, R.string.save, multi = true) { if (it.isNotEmpty()) { remember(); m.text = it; view.invalidate() } } }
        }
        crop = CropView(this).apply { visibility = View.GONE; setBackgroundColor(0xFF060D1A.toInt()) }
        busy = label(getString(R.string.working), 14f, Color.WHITE).apply {
            background = round(0xB3082653.toInt(), 16)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        panel = column { setBackgroundColor(col(R.color.card)) }
        show(column {
            setBackgroundColor(col(R.color.bg))
            addView(
                bar(
                    title,
                    iconButton(R.drawable.ic_prev, R.string.prev_page) { turn(-1) },
                    iconButton(R.drawable.ic_next, R.string.next_page) { turn(1) },
                ), lin(MATCH, WRAP)
            )
            addView(FrameLayout(context).apply {
                addView(view, fr(MATCH, MATCH))
                addView(crop, fr(MATCH, MATCH))
                addView(busy, fr(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL) { topMargin = dp(12) })
            }, lin(MATCH, 0, 1f))
            addView(panel, lin(MATCH, WRAP))
        })
        onBackPressedDispatcher.addCallback(this) { if (mode == Mode.VIEW) finish() else enter(Mode.VIEW) }
        Store.observe(observer)
        enter(Mode.VIEW)
        load()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        if (::page.isInitialized) out.putString(ScanActivity.PAGE, page.id)
    }

    override fun onStop() {
        super.onStop()
        if (::page.isInitialized && mode == Mode.DRAW) Store.save(doc)
    }

    override fun onDestroy() {
        super.onDestroy()
        Store.unobserve(observer)
        loader.shutdown()
    }

    private fun refresh() {
        if (doc.page(page.id) == null) {
            page = doc.pages.firstOrNull() ?: return finish()
            enter(Mode.VIEW)
            load()
        }
        val i = doc.pages.indexOf(page)
        title.text = getString(R.string.page_of, i + 1, doc.pages.size)
        val ready = Store.file(doc, page).exists()
        busy.setText(if (page.error) R.string.page_error else R.string.working)
        busy.visibility = if (ready && !page.error) View.GONE else View.VISIBLE
        val f = Store.shown(doc, page)
        if (f != null && f.path != loaded) picture(f)
    }

    private fun picture(f: File) {
        val same = loaded?.substringAfterLast('/')?.startsWith(page.id) == true
        loaded = f.path
        loader.execute {
            val b = BitmapFactory.decodeFile(f.path)
            ui.post { if (loaded == f.path && b != null) view.show(b, same) }
        }
    }

    private fun load() {
        loaded = null
        undo.clear()
        view.show(null, false)
        view.marks = page.marks
        refresh()
    }

    private fun turn(by: Int) {
        val i = doc.pages.indexOf(page) + by
        if (i !in doc.pages.indices) return
        flush()
        if (mode == Mode.CROP) enter(Mode.VIEW)
        if (mode == Mode.DRAW) Store.save(doc)
        page = doc.pages[i]
        load()
        enter(mode)
    }

    /** Apply a slider change that is still waiting. */
    private fun flush() {
        if (pending) {
            ui.removeCallbacks(apply)
            apply.run()
        }
    }

    private fun enter(m: Mode) {
        flush()
        if (mode == Mode.DRAW && m != Mode.DRAW) Store.save(doc)
        // Leaving the crop without Done puts both sides of a card back.
        sidesWere?.let { was -> page.sides.zip(was).forEach { (s, w) -> s.quad = w.first; s.turn = w.second } }
        sidesWere = if (m == Mode.CROP) page.sides.map { it.quad to it.turn } else null
        mode = m
        view.editing = m == Mode.DRAW
        crop.visibility = if (m == Mode.CROP) View.VISIBLE else View.GONE
        if (m != Mode.CROP) crop.photo = null
        panel.removeAllViews()
        when (m) {
            Mode.VIEW -> viewPanel()
            Mode.CROP -> cropPanel()
            Mode.LOOK -> lookPanel()
            Mode.DRAW -> drawPanel()
        }
    }

    private fun strip(vararg tools: View) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        addView(row {
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(4), dp(6), dp(4))
            tools.forEach { addView(it) }
        })
    }

    private fun viewPanel() = panel.addView(
        strip(
            tool(R.drawable.ic_crop, R.string.crop) { enter(Mode.CROP) },
            tool(R.drawable.ic_rotate, R.string.rotate) { PagesActivity.rotate(doc, page) },
            tool(R.drawable.ic_enhance, R.string.enhance) { enter(Mode.LOOK) },
            tool(R.drawable.ic_edit, R.string.annotate) { enter(Mode.DRAW) },
            tool(R.drawable.ic_signature, R.string.sign) { enter(Mode.DRAW); sign() },
            tool(R.drawable.ic_ocr, R.string.text) {
                startActivity(Intent(this, TextActivity::class.java).putExtra(ScanActivity.DOC, doc.id).putExtra(ScanActivity.PAGE, page.id))
            },
            tool(R.drawable.ic_retake, R.string.retake) { PagesActivity.retake(this, doc, page) },
            tool(R.drawable.ic_delete, R.string.delete, col(R.color.danger)) {
                confirm(getString(R.string.delete_page), getString(R.string.no_undo), R.string.delete) {
                    val i = doc.pages.indexOf(page)
                    val gone = page
                    if (doc.pages.size > 1) {
                        page = doc.pages[if (i + 1 < doc.pages.size) i + 1 else i - 1]
                        Store.delete(doc, gone)
                        load()
                    } else {
                        Store.delete(doc)
                        finish()
                    }
                }
            },
        ), lin(MATCH, WRAP)
    )

    private fun ends(cancel: Boolean, done: () -> Unit) = row {
        setPadding(dp(12), dp(4), dp(12), dp(10))
        if (cancel) addView(button(R.string.cancel, false) { enter(Mode.VIEW) }, lin(0, WRAP, 1f) { marginEnd = dp(12) })
        addView(button(R.string.done, true, R.drawable.ic_check, done), lin(0, WRAP, 1f))
    }

    // ---- Crop ----

    private fun cropPanel(at: Int = 0) {
        val side = page.sides.getOrNull(at)
        crop.quad = (if (side != null) side.quad else page.quad) ?: CropView.FULL
        crop.photo = null
        val target = page
        val src = Store.source(doc, page, at)
        val run = ++cropRun
        // Keep the corners set so far when moving to the other side of a card.
        fun keep() {
            if (crop.photo == null) return
            if (side != null) side.quad = crop.quad.copyOf() else page.quad = crop.quad.copyOf()
        }
        fun change(to: Int) { keep(); panel.removeAllViews(); cropPanel(to) }
        if (page.sides.size > 1) panel.addView(
            choices(listOf(0 to getString(R.string.front), 1 to getString(R.string.back_side)), at) { change(it) },
            lin(WRAP, WRAP) { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(10) },
        )
        loader.execute {
            val b = try { upright(src) } catch (e: Exception) { null }
            ui.post { if (mode == Mode.CROP && page === target && run == cropRun) { if (b == null) { toast(R.string.page_error); enter(Mode.VIEW) } else crop.photo = b } }
        }
        panel.addView(strip(
            tool(R.drawable.ic_auto, R.string.find_page) {
                loader.execute {
                    val q = try { Native.detect(src.path, null)?.copyOf(8) } catch (e: Exception) { null }
                    ui.post { if (mode == Mode.CROP && page === target && run == cropRun) if (q != null) crop.quad = q else toast(R.string.not_found) }
                }
            },
            tool(R.drawable.ic_full, R.string.whole_photo) { crop.quad = CropView.FULL },
            *if (side == null) emptyArray() else arrayOf(tool(R.drawable.ic_rotate, R.string.turn_side) {
                side.turn = (side.turn + 1) % 4
                toast(getString(R.string.turned, side.turn * 90))
            }),
        ), lin(MATCH, WRAP))
        panel.addView(ends(true) {
            if (crop.photo != null) {
                keep()
                sidesWere = null
                Store.edited(doc, page, reread = true)
            }
            enter(Mode.VIEW)
        }, lin(MATCH, WRAP))
    }

    private fun upright(f: File): Bitmap? = Thumbs.decode(f, 1200)?.let { Importer.upright(it, ExifInterface(f.path)) }

    // ---- Colour and light ----

    private fun lookPanel() {
        fun later() {
            ui.removeCallbacks(apply)
            pending = true
            ui.postDelayed(apply, 120)
        }
        panel.addView(column {
            setPadding(dp(16), dp(12), dp(16), 0)
            addView(choices(
                listOf(
                    Filter.COLOR to getString(R.string.colour), Filter.GREY to getString(R.string.grey),
                    Filter.BW to getString(R.string.bw), Filter.ORIGINAL to getString(R.string.original),
                ), page.filter,
            ) { page.filter = it; later() }, lin(MATCH, WRAP))
            val pct = { v: Int -> if (v > 0) "+$v" else "$v" }
            addView(slider(R.drawable.ic_sun, getString(R.string.brightness), -100, 100, page.brightness, pct) { v, _ -> page.brightness = v; later() }, lin(MATCH, WRAP) { topMargin = dp(6) })
            addView(slider(R.drawable.ic_contrast, getString(R.string.contrast), -100, 100, page.contrast, pct) { v, _ -> page.contrast = v; later() })
            addView(slider(R.drawable.ic_sharpen, getString(R.string.sharpness), -100, 100, page.sharpness, pct) { v, _ -> page.sharpness = v; later() })
        }, lin(MATCH, WRAP))
        panel.addView(strip(
            tool(R.drawable.ic_auto, R.string.recommended) {
                page.brightness = 0; page.contrast = 0; page.sharpness = 0
                later()
                panel.removeAllViews()
                lookPanel()
            },
            tool(R.drawable.ic_copy, R.string.all_pages) {
                flush()
                doc.pages.filter { it !== page }.forEach {
                    it.filter = page.filter; it.brightness = page.brightness; it.contrast = page.contrast; it.sharpness = page.sharpness
                    Store.edited(doc, it, reread = false)
                }
                toast(R.string.applied_all)
            },
        ), lin(MATCH, WRAP))
        panel.addView(ends(false) { enter(Mode.VIEW) }, lin(MATCH, WRAP))
    }

    // ---- Drawing, text and signature ----

    private fun remember() {
        undo.addLast(page.marks.map { it.copy() })
        if (undo.size > 50) undo.removeFirst()
    }

    private fun drawPanel() {
        val tools = LinkedHashMap<MarkType?, View>()
        fun use(t: MarkType?) {
            view.tool = t
            tools.forEach { (k, v) -> v.background = if (k == t) pressable(col(R.color.accent_soft), 12) else pressable(Color.TRANSPARENT, 12) }
        }
        fun add(t: MarkType?, ic: Int, name: Int) = tool(ic, name) { use(t) }.also { tools[t] = it }
        panel.addView(strip(
            add(MarkType.PEN, R.drawable.ic_edit, R.string.pen),
            add(MarkType.MARKER, R.drawable.ic_marker, R.string.highlighter),
            tool(R.drawable.ic_text, R.string.type_text) {
                ask(R.string.type_text, "", R.string.add, multi = true) {
                    if (it.isNotEmpty()) { place(Mark(MarkType.TEXT, view.color, 0.035f, view.centre(), it)); use(null); keepSelected() }
                }
            },
            tool(R.drawable.ic_signature, R.string.sign) { sign() },
            add(MarkType.ARROW, R.drawable.ic_arrow, R.string.arrow),
            add(MarkType.BOX, R.drawable.ic_box, R.string.box),
            add(MarkType.COVER, R.drawable.ic_cover, R.string.cover),
            add(null, R.drawable.ic_manual, R.string.move_items),
        ), lin(MATCH, WRAP))
        val colours = row { setPadding(dp(12), 0, dp(4), 0) }
        fun swatches() {
            colours.removeAllViews()
            COLOURS.forEach { (c, name) ->
                val on = view.color == c
                colours.addView(FrameLayout(this).apply {
                    contentDescription = getString(name)
                    isSelected = on
                    addView(View(context).apply { background = round(c, 16, if (on) 0 else col(R.color.line)) }, fr(dp(if (on) 32 else 24), dp(if (on) 32 else 24), Gravity.CENTER))
                    setOnClickListener {
                        view.color = c
                        view.selected?.let { s -> remember(); s.color = c; view.invalidate() }
                        swatches()
                    }
                }, lin(dp(42), dp(48)))
            }
            colours.addView(View(this), lin(0, 1, 1f))
            colours.addView(iconButton(R.drawable.ic_undo, R.string.undo) {
                val was = undo.removeLastOrNull() ?: return@iconButton toast(R.string.nothing_to_undo)
                page.marks.clear()
                page.marks.addAll(was)
                view.select(null)
            })
        }
        swatches()
        panel.addView(colours, lin(MATCH, WRAP))
        panel.addView(slider(R.drawable.ic_edit, getString(R.string.thickness), 1, 20, (view.stroke * 1000).toInt()) { v, _ -> view.stroke = v / 1000f }.apply { setPadding(dp(16), 0, dp(16), 0) }, lin(MATCH, WRAP))
        panel.addView(ends(false) { enter(Mode.VIEW) }, lin(MATCH, WRAP))
        use(MarkType.PEN)
        selectNone = { use(null) }
    }

    private var selectNone: () -> Unit = {}

    private fun keepSelected() = view.select(page.marks.lastOrNull())

    private fun place(m: Mark) {
        remember()
        page.marks.add(m)
        view.invalidate()
    }

    private fun sign() {
        val saved = Prefs.signatures
        if (saved.isEmpty()) return newSignature()
        sheet(getString(R.string.sign)) { s ->
            saved.forEachIndexed { i, m ->
                addView(row {
                    val thumb = PageThumb(context).apply {
                        val w = dp(220)
                        val h = dp(64)
                        val k = kotlin.math.min(w * 0.9f, h * 0.9f / m.aspect)
                        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        val shown = Mark(MarkType.SIGN, m.color, k / h, floatArrayOf(0.5f, 0.5f), strokes = m.strokes, aspect = m.aspect, image = m.image)
                        com.yovaraj.scannora.data.MarkPainter.draw(android.graphics.Canvas(b), w.toFloat(), h.toFloat(), listOf(shown))
                        setImageBitmap(b)
                        background = pressable(Color.WHITE, 12, col(R.color.line))
                        contentDescription = getString(R.string.use_signature, i + 1)
                        setOnClickListener { s.dismiss(); put(m) }
                    }
                    addView(thumb, lin(0, dp(72), 1f))
                    addView(iconButton(R.drawable.ic_delete, R.string.delete, col(R.color.danger)) {
                        Prefs.signatures = Prefs.signatures.filterIndexed { n, _ -> n != i }
                        s.dismiss()
                        sign()
                    })
                }, lin(MATCH, WRAP) { bottomMargin = dp(8) })
            }
            addView(button(R.string.new_signature, false, R.drawable.ic_add) { s.dismiss(); newSignature() }, lin(MATCH, WRAP) { topMargin = dp(8) })
            addView(fromPicture { s.dismiss() }, lin(MATCH, WRAP) { topMargin = dp(10) })
        }
    }

    private fun put(m: Mark) {
        val s = m.copy()
        s.pts = view.centre()
        selectNone()
        place(s)
        keepSelected()
    }

    private fun newSignature() {
        sheet(getString(R.string.new_signature)) { s ->
            val pad = SignPad(this@EditActivity).apply { background = round(Color.WHITE, 12, col(R.color.line)); contentDescription = getString(R.string.new_signature) }
            addView(pad, lin(MATCH, dp(200)))
            addView(row {
                addView(button(R.string.clear, false) { pad.clear() }, lin(0, WRAP, 1f) { marginEnd = dp(12) })
                addView(button(R.string.use, true) {
                    if (pad.isEmpty) toast(R.string.sign_first) else { s.dismiss(); adopt(pad.toMark()) }
                }, lin(0, WRAP, 1f))
            }, lin(MATCH, WRAP) { topMargin = dp(14) })
            addView(fromPicture { s.dismiss() }, lin(MATCH, WRAP) { topMargin = dp(12) })
            addView(label(getString(R.string.signature_note), 13f, col(R.color.soft)), lin(MATCH, WRAP) { topMargin = dp(10) })
        }
    }

    private fun fromPicture(first: () -> Unit) =
        button(R.string.sign_picture, false, R.drawable.ic_import) { first(); pickSignature.launch(arrayOf("image/*")) }

    /** Keep a signature for next time and place it on the page. */
    private fun adopt(m: Mark) {
        Prefs.signatures = (listOf(m) + Prefs.signatures).take(5)
        put(m)
    }

    private fun pictureSignature(uri: Uri) {
        if (mode != Mode.DRAW) enter(Mode.DRAW)
        sheet(getString(R.string.sign_picture)) { s ->
            var photo: Bitmap? = null
            var ink: Bitmap? = null
            var saving = false
            // Tinted, so it is easy to see what has become see-through.
            val shown = ImageView(context).apply {
                background = round(0xFFD6E6FB.toInt(), 12, col(R.color.line))
                setPadding(dp(12), dp(12), dp(12), dp(12))
                contentDescription = getString(R.string.sign_picture)
            }
            val clear = CheckBox(context).apply {
                setText(R.string.remove_background)
                isChecked = true
                isEnabled = false
                minHeight = dp(48)
                setTextColor(col(R.color.ink))
                setOnCheckedChangeListener { _, on ->
                    if (on && ink == null) { toast(R.string.no_ink, true); isChecked = false }
                    shown.setImageBitmap(if (isChecked) ink else photo)
                }
            }
            val wait = label(getString(R.string.working), 14f, 0xFF082653.toInt())
            addView(FrameLayout(context).apply {
                addView(shown, fr(MATCH, MATCH))
                addView(wait, fr(WRAP, WRAP, Gravity.CENTER))
            }, lin(MATCH, dp(200)))
            addView(clear, lin(MATCH, WRAP) { topMargin = dp(6) })
            addView(label(getString(R.string.sign_picture_hint), 13f, col(R.color.soft)), lin(MATCH, WRAP))
            addView(row {
                addView(button(R.string.cancel, false) { s.dismiss() }, lin(0, WRAP, 1f) { marginEnd = dp(12) })
                addView(button(R.string.use, true) {
                    val b = (if (clear.isChecked) ink else photo) ?: return@button
                    if (saving) return@button
                    saving = true
                    loader.execute {
                        val m = runCatching { Signs.toMark(b) }
                        ui.post {
                            if (isDestroyed) return@post
                            s.dismiss()
                            m.onSuccess { adopt(it) }.onFailure { toast(R.string.bad_picture, true) }
                        }
                    }
                }, lin(0, WRAP, 1f))
            }, lin(MATCH, WRAP) { topMargin = dp(14) })
            loader.execute {
                val r = runCatching { Signs.read(contentResolver, uri).let { it to Signs.inkOnly(it) } }
                ui.post {
                    if (isDestroyed || !s.isShowing) return@post
                    r.onFailure {
                        Log.w("Scannora", "Signature picture failed", it)
                        s.dismiss()
                        toast(R.string.bad_picture, true)
                    }.onSuccess { (p, i) ->
                        photo = p
                        ink = i
                        wait.visibility = View.GONE
                        clear.isEnabled = true
                        if (i == null) { clear.isChecked = false; toast(R.string.no_ink, true) } else shown.setImageBitmap(i)
                    }
                }
            }
        }
    }

    companion object {
        private val COLOURS = listOf(
            0xFF082653.toInt() to R.string.navy, 0xFF000000.toInt() to R.string.black, 0xFF0B3FBF.toInt() to R.string.blue,
            0xFFD32F2F.toInt() to R.string.red, 0xFF1B8A4B.toInt() to R.string.green, 0xFFFFE14D.toInt() to R.string.yellow,
        )
    }
}
