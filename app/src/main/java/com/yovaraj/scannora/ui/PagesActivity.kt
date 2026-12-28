package com.yovaraj.scannora.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.yovaraj.scannora.R
import com.yovaraj.scannora.data.Doc
import com.yovaraj.scannora.data.Page
import com.yovaraj.scannora.data.Store

/** One document: sort its pages by dragging, add more, then save or share. */
class PagesActivity : Screen() {
    private lateinit var doc: Doc
    private lateinit var title: TextView
    private lateinit var star: ImageView
    private val adapter = Pages()
    private var dragging = false
    private val observer = { if (!dragging) refresh() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        doc = Store.doc(intent.getStringExtra(ScanActivity.DOC)) ?: return finish()
        title = label(doc.title, 18f, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            contentDescription = null
            setOnClickListener { rename() }
        }
        star = iconButton(R.drawable.ic_star, R.string.star, col(R.color.orange)) { doc.star = !doc.star; Store.save(doc) }
        val more = iconButton(R.drawable.ic_more, R.string.more) {
            menu(
                it,
                R.string.rename to { rename() },
                R.string.reverse to { doc.pages.reverse(); Store.save(doc) },
                R.string.print to { SaveSheet(this, doc).print() },
                R.string.delete to {
                    confirm(getString(R.string.delete_doc, doc.title), getString(R.string.no_undo), R.string.delete) { Store.delete(doc); finish() }
                },
            )
        }
        val columns = (resources.configuration.screenWidthDp / 170).coerceAtLeast(2)
        val list = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(context, columns)
            adapter = this@PagesActivity.adapter
            clipToPadding = false
            setPadding(dp(10), dp(4), dp(10), dp(16))
        }
        ItemTouchHelper(Drag()).attachToRecyclerView(list)
        val bottom = row {
            setBackgroundColor(col(R.color.card))
            setPadding(dp(8), dp(6), dp(12), dp(6))
            addView(tool(R.drawable.ic_scan, R.string.add_page) {
                startActivity(Intent(context, ScanActivity::class.java).putExtra(ScanActivity.DOC, doc.id).putExtra(ScanActivity.RETURN, true))
            })
            addView(tool(R.drawable.ic_ocr, R.string.text) {
                startActivity(Intent(context, TextActivity::class.java).putExtra(ScanActivity.DOC, doc.id))
            })
            addView(View(context), lin(0, 1, 1f))
            addView(button(R.string.save_share, true, R.drawable.ic_pdf) { SaveSheet(this@PagesActivity, doc).open() })
        }
        show(column {
            setBackgroundColor(col(R.color.bg))
            addView(bar(title, star, more), lin(MATCH, WRAP))
            addView(label(getString(R.string.drag_hint), 13f, col(R.color.soft)).apply { setPadding(dp(20), 0, dp(20), dp(6)) }, lin(MATCH, WRAP))
            addView(list, lin(MATCH, 0, 1f))
            addView(bottom, lin(MATCH, WRAP))
        })
        Store.observe(observer)
    }

    override fun onStart() {
        super.onStart()
        if (::doc.isInitialized) refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        Store.unobserve(observer)
    }

    private fun refresh() {
        if (Store.doc(doc.id) == null) return finish()
        if (doc.pages.isEmpty()) {
            Store.delete(doc)
            return finish()
        }
        title.text = doc.title
        star.setImageResource(if (doc.star) R.drawable.ic_star_full else R.drawable.ic_star)
        star.contentDescription = getString(if (doc.star) R.string.unstar else R.string.star)
        adapter.notifyDataSetChanged()
    }

    private fun rename() = ask(R.string.rename, doc.title, R.string.save) { if (it.isNotEmpty()) { doc.title = it; Store.save(doc) } }

    private fun edit(p: Page) = startActivity(
        Intent(this, EditActivity::class.java).putExtra(ScanActivity.DOC, doc.id).putExtra(ScanActivity.PAGE, p.id)
    )

    private fun shift(p: Page, by: Int) {
        val i = doc.pages.indexOf(p)
        if (i < 0 || i + by !in doc.pages.indices) return
        doc.pages.add(i + by, doc.pages.removeAt(i))
        Store.save(doc)
    }

    private fun options(at: View, p: Page) = menu(
        at,
        R.string.rotate to { rotate(doc, p) },
        R.string.retake to { retake(this, doc, p) },
        R.string.earlier to { shift(p, -1) },
        R.string.later to { shift(p, 1) },
        R.string.delete to { confirm(getString(R.string.delete_page), getString(R.string.no_undo), R.string.delete) { Store.delete(doc, p) } },
    )

    private inner class Drag : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.START or ItemTouchHelper.END, 0,
    ) {
        override fun onMove(r: RecyclerView, a: RecyclerView.ViewHolder, b: RecyclerView.ViewHolder): Boolean {
            val (from, to) = a.bindingAdapterPosition to b.bindingAdapterPosition
            if (from !in doc.pages.indices || to !in doc.pages.indices) return false
            doc.pages.add(to, doc.pages.removeAt(from))
            adapter.notifyItemMoved(from, to)
            return true
        }

        override fun onSwiped(h: RecyclerView.ViewHolder, dir: Int) = Unit

        override fun onSelectedChanged(h: RecyclerView.ViewHolder?, s: Int) {
            super.onSelectedChanged(h, s)
            if (h != null) {
                dragging = true
                h.itemView.animate().scaleX(1.05f).scaleY(1.05f).setDuration(120).start()
            }
        }

        override fun clearView(r: RecyclerView, h: RecyclerView.ViewHolder) {
            super.clearView(r, h)
            h.itemView.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            dragging = false
            r.post { Store.save(doc) }
        }
    }

    private class Card(root: View, val pic: PageThumb, val num: TextView, val more: View) : RecyclerView.ViewHolder(root)

    private inner class Pages : RecyclerView.Adapter<Card>() {
        override fun getItemCount() = if (::doc.isInitialized) doc.pages.size else 0

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): Card {
            val pic = PageThumb(this@PagesActivity)
            val num = label("", 14f, bold = true)
            val more = iconButton(R.drawable.ic_more, R.string.more, col(R.color.soft)) {}
            val root = column {
                background = pressable(col(R.color.card), 16, col(R.color.line))
                setPadding(dp(8), dp(8), dp(8), 0)
                addView(FrameLayout(context).apply { addView(pic, fr(MATCH, dp(200))) }, lin(MATCH, WRAP))
                addView(row {
                    addView(num, lin(0, WRAP, 1f) { marginStart = dp(6) })
                    addView(more)
                }, lin(MATCH, WRAP))
                layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) }
            }
            return Card(root, pic, num, more)
        }

        override fun onBindViewHolder(h: Card, i: Int) {
            val p = doc.pages[i]
            val ready = Store.file(doc, p).exists()
            h.num.text = if (p.error) getString(R.string.page_error) else "${i + 1}" + if (ready) "" else " · " + getString(R.string.working)
            h.itemView.contentDescription = getString(R.string.page_n, i + 1)
            h.pic.marks = p.marks
            Thumbs.load(h.pic, Store.shown(doc, p), dp(150))
            h.pic.alpha = if (ready) 1f else 0.45f
            h.itemView.setOnClickListener { edit(p) }
            // Numbers shift while dragging, so look the page up again.
            h.more.setOnClickListener { options(it, p) }
        }
    }

    companion object {
        fun rotate(d: Doc, p: Page) {
            p.rotation = (p.rotation + 1) % 4
            p.marks.forEach { it.turned() }
            Store.edited(d, p, reread = true)
        }

        fun retake(a: Screen, d: Doc, p: Page) {
            fun go(side: Int) = a.startActivity(
                Intent(a, ScanActivity::class.java).putExtra(ScanActivity.DOC, d.id).putExtra(ScanActivity.PAGE, p.id)
                    .putExtra(ScanActivity.RETURN, true).putExtra(ScanActivity.SIDE, side)
            )
            if (!p.isCard) return go(-1)
            AlertDialog.Builder(a).setTitle(R.string.retake)
                .setItems(arrayOf(a.getString(R.string.front), a.getString(R.string.back_side))) { _, i -> go(i) }.show()
        }
    }
}
