package com.yovaraj.scannora.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.IntentCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.yovaraj.scannora.R
import com.yovaraj.scannora.data.Doc
import com.yovaraj.scannora.data.Importer
import com.yovaraj.scannora.data.Prefs
import com.yovaraj.scannora.data.Store

/** The library: every scan, with search, folders and favourites. */
class HomeActivity : Screen() {
    private var query = ""
    private var folder: String? = null
    private var starred = false
    private var shown = listOf<Doc>()

    /** Documents ticked for merging, in the order they will be joined. Null when not choosing. */
    private var chosen: List<Doc>? = null
    private lateinit var actions: LinearLayout
    private lateinit var mergeBar: LinearLayout

    private lateinit var list: RecyclerView
    private lateinit var empty: LinearLayout
    private lateinit var emptyText: android.widget.TextView
    private lateinit var chips: LinearLayout
    private lateinit var leaving: OnBackPressedCallback
    private val adapter = Docs()
    private val observer = { refresh() }

    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { bring(it) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val head = row {
            setPadding(dp(16), dp(8), dp(4), dp(4))
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_mark); background = round(0xFFFFFFFF.toInt(), 12) }, lin(dp(44), dp(44)))
            addView(label(getString(R.string.app_name), 24f, bold = true), lin(0, WRAP, 1f) { marginStart = dp(12) })
            addView(iconButton(R.drawable.ic_sort, R.string.sort) {
                menu(it, R.string.sort_date to { Prefs.sortByName = false; refresh() }, R.string.sort_name to { Prefs.sortByName = true; refresh() })
            })
            addView(iconButton(R.drawable.ic_settings, R.string.settings) { startActivity(Intent(context, SettingsActivity::class.java)) })
        }
        val search: EditText = field("", getString(R.string.search)).apply {
            background = round(col(R.color.card), 24, col(R.color.line))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable) { query = s.toString().trim(); refresh() }
            })
        }
        chips = row { setPadding(dp(16), dp(4), dp(8), dp(4)) }
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@HomeActivity.adapter
            clipToPadding = false
            setPadding(dp(16), dp(4), dp(16), dp(104))
        }
        empty = column {
            gravity = Gravity.CENTER
            setPadding(dp(40), 0, dp(40), dp(80))
            addView(icon(R.drawable.ic_scan, col(R.color.accent)), lin(dp(88), dp(88)))
            emptyText = label("", 16f, col(R.color.soft)).apply { gravity = Gravity.CENTER }
            addView(emptyText, lin(WRAP, WRAP) { topMargin = dp(12) })
        }
        actions = row {
            addView(button(R.string.import_files, false, R.drawable.ic_import) { pick.launch(ScanActivity.IMPORT_TYPES) }, lin(0, dp(56), 1f) { marginEnd = dp(12) })
            addView(button(R.string.scan, true, R.drawable.ic_scan) { startActivity(Intent(context, ScanActivity::class.java)) }, lin(0, dp(56), 1.4f))
        }
        mergeBar = row { visibility = View.GONE }
        show(FrameLayout(this).apply {
            setBackgroundColor(col(R.color.bg))
            addView(column {
                addView(head, lin(MATCH, WRAP))
                addView(search, lin(MATCH, WRAP) { setMargins(dp(16), dp(4), dp(16), dp(6)) })
                addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(chips) }, lin(MATCH, WRAP))
                addView(FrameLayout(context).apply { addView(list, fr(MATCH, MATCH)); addView(empty, fr(MATCH, MATCH)) }, lin(MATCH, 0, 1f))
            }, fr(MATCH, MATCH))
            addView(actions, fr(MATCH, WRAP, Gravity.BOTTOM) { setMargins(dp(16), 0, dp(16), dp(20)) })
            addView(mergeBar, fr(MATCH, WRAP, Gravity.BOTTOM))
        })
        leaving = onBackPressedDispatcher.addCallback(this, false) { choose(null) }
        // Don't pop up the keyboard when the app opens.
        head.isFocusableInTouchMode = true
        head.requestFocus()
        if (state == null) received(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        received(intent)
    }

    private fun received(i: Intent) {
        val uris = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList<Uri>()
            else -> return
        }
        // Only accept files handed over by other apps, never paths into this app's own storage.
        bring(uris.filter { it.scheme == "content" && it.authority != "$packageName.files" })
    }

    private fun bring(uris: List<Uri>) {
        if (uris.isEmpty()) return
        toast(R.string.importing)
        val d = Store.create(ScanActivity.newTitle(this))
        Importer.add(this, d, uris) { ok, bad ->
            if (bad > 0) toast(resources.getQuantityString(R.plurals.import_failed, bad, bad), true)
            if (ok == 0) Store.delete(d) else if (!isDestroyed) open(d)
        }
    }

    override fun onStart() {
        super.onStart()
        Store.observe(observer)
        refresh()
    }

    override fun onStop() {
        super.onStop()
        Store.unobserve(observer)
    }

    private fun open(d: Doc) = startActivity(Intent(this, PagesActivity::class.java).putExtra(ScanActivity.DOC, d.id))

    private fun refresh() {
        val folders = Store.folders()
        if (folder !in folders) folder = null
        chips.removeAllViews()
        fun add(name: String, on: Boolean, act: () -> Unit) =
            chips.addView(chip(name, on) { act(); refresh() }, lin(WRAP, WRAP) { marginEnd = dp(8) })
        add(getString(R.string.all), folder == null && !starred) { folder = null; starred = false }
        add(getString(R.string.starred), starred) { starred = !starred; folder = null }
        folders.forEach { f -> add(f, folder == f) { folder = if (folder == f) null else f; starred = false } }

        shown = Store.docs.filter { d ->
            d.pages.isNotEmpty() && (folder == null || d.folder == folder) && (!starred || d.star) &&
                (query.isEmpty() || d.title.contains(query, true) || d.pages.any { it.plain?.contains(query, true) == true })
        }.let { l -> if (Prefs.sortByName) l.sortedBy { it.title.lowercase() } else l.sortedByDescending { it.modified } }
        chosen?.let { c -> chosen = c.filter { it in Store.docs }.ifEmpty { null } }
        paintMerge()
        adapter.notifyDataSetChanged()
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        emptyText.setText(if (Store.docs.none { it.pages.isNotEmpty() }) R.string.empty else R.string.no_match)
    }

    // ---- Merging ----

    private fun choose(l: List<Doc>?) {
        chosen = l
        refresh()
    }

    private fun toggle(d: Doc) {
        val c = chosen ?: return
        choose(if (d in c) c - d else c + d)
    }

    private fun paintMerge() {
        val c = chosen
        leaving.isEnabled = c != null
        actions.visibility = if (c == null) View.VISIBLE else View.GONE
        mergeBar.visibility = if (c == null) View.GONE else View.VISIBLE
        mergeBar.removeAllViews()
        if (c == null) return
        mergeBar.addView(column {
            background = round(col(R.color.card), 0, col(R.color.line))
            isClickable = true
            setPadding(dp(16), dp(14), dp(16), dp(16))
            addView(label(getString(R.string.merge_hint), 14f, col(R.color.soft)), lin(MATCH, WRAP) { bottomMargin = dp(12) })
            addView(row {
                addView(button(R.string.cancel, false) { choose(null) }, lin(0, WRAP, 1f) { marginEnd = dp(12) })
                addView(button(R.string.merge, true, R.drawable.ic_combine) { if (c.size > 1) merge(c) }.apply {
                    alpha = if (c.size > 1) 1f else 0.4f
                    isEnabled = c.size > 1
                }, lin(0, WRAP, 1f))
            }, lin(MATCH, WRAP))
        }, lin(MATCH, WRAP))
    }

    private fun merge(from: List<Doc>) {
        sheet(resources.getQuantityString(R.plurals.merge_title, from.size, from.size)) { s ->
            val name = field(getString(R.string.merged_name, from[0].title), getString(R.string.file_name))
            val keep = CheckBox(context).apply {
                setText(R.string.keep_originals)
                isChecked = true
                minHeight = dp(48)
                setTextColor(col(R.color.ink))
            }
            addView(name, lin(MATCH, WRAP))
            addView(keep, lin(MATCH, WRAP) { topMargin = dp(8) })
            addView(button(R.string.merge, true, R.drawable.ic_combine) {
                val title = name.text.toString().trim().ifEmpty { from[0].title }
                val drop = !keep.isChecked
                s.dismiss()
                toast(R.string.working)
                Store.merge(from, title) { d ->
                    if (d == null) return@merge toast(R.string.merge_failed, true)
                    if (drop) from.forEach { Store.delete(it) }
                    choose(null)
                    if (!isDestroyed) open(d)
                }
            }, lin(MATCH, WRAP) { topMargin = dp(12) })
        }
    }

    private fun options(at: View, d: Doc) = menu(
        at,
        (if (d.star) R.string.unstar else R.string.star) to { d.star = !d.star; Store.save(d) },
        R.string.rename to { ask(R.string.rename, d.title, R.string.save) { if (it.isNotEmpty()) { d.title = it; Store.save(d) } } },
        R.string.merge_with to { choose(listOf(d)) },
        R.string.move to { move(d) },
        R.string.delete to {
            confirm(getString(R.string.delete_doc, d.title), getString(R.string.no_undo), R.string.delete) { Store.delete(d) }
        },
    )

    private fun move(d: Doc) {
        sheet(getString(R.string.move)) { s ->
            val go = { f: String -> d.folder = f; Store.save(d); s.dismiss() }
            addView(choices(listOf("" to getString(R.string.no_folder)) + Store.folders().map { it to it }, d.folder) { go(it) }, lin(MATCH, WRAP))
            val f = field("", getString(R.string.new_folder))
            addView(f, lin(MATCH, WRAP) { topMargin = dp(16) })
            addView(button(R.string.create_folder) { f.text.toString().trim().let { if (it.isNotEmpty()) go(it) } }, lin(MATCH, WRAP) { topMargin = dp(12) })
        }
    }

    private class Card(val root: LinearLayout, val pic: ImageView, val title: android.widget.TextView, val info: android.widget.TextView, val star: View, val more: View, val badge: android.widget.TextView) :
        RecyclerView.ViewHolder(root)

    private inner class Docs : RecyclerView.Adapter<Card>() {
        override fun getItemCount() = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): Card {
            val pic = ImageView(this@HomeActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = round(col(R.color.bg), 8, col(R.color.line)); clipToOutline = true }
            val title = label("", 16f, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
            val info = label("", 13f, col(R.color.soft)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            val star = icon(R.drawable.ic_star_full, col(R.color.orange))
            val more = iconButton(R.drawable.ic_more, R.string.more, col(R.color.soft)) {}
            val badge = label("", 14f, android.graphics.Color.WHITE, true).apply { gravity = Gravity.CENTER }
            val root = row {
                background = pressable(col(R.color.card), 16, col(R.color.line))
                setPadding(dp(12), dp(12), dp(4), dp(12))
                addView(FrameLayout(context).apply {
                    addView(pic, fr(MATCH, MATCH))
                    addView(badge, fr(dp(28), dp(28), Gravity.CENTER))
                }, lin(dp(54), dp(72)))
                addView(column { addView(title); addView(info, lin(WRAP, WRAP) { topMargin = dp(4) }) }, lin(0, WRAP, 1f) { marginStart = dp(14) })
                addView(star, lin(dp(20), dp(20)))
                addView(more)
                layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) }
            }
            return Card(root, pic, title, info, star, more, badge)
        }

        override fun onBindViewHolder(h: Card, i: Int) {
            val d = shown[i]
            h.title.text = d.title
            val n = resources.getQuantityString(R.plurals.pages, d.pages.size, d.pages.size)
            val day = DateUtils.getRelativeTimeSpanString(d.modified, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            h.info.text = listOf(n, day, d.folder).filter { it.isNotEmpty() }.joinToString(" · ")
            h.star.visibility = if (d.star) View.VISIBLE else View.GONE
            Thumbs.load(h.pic, Store.shown(d, d.pages.first()), dp(54))
            val c = chosen
            val place = c?.indexOf(d) ?: -1
            h.badge.visibility = if (c == null) View.GONE else View.VISIBLE
            h.badge.text = if (place >= 0) "${place + 1}" else ""
            h.badge.background = round(if (place >= 0) 0xFF0669DB.toInt() else 0xE6FFFFFF.toInt(), 14, if (place >= 0) 0xFFFFFFFF.toInt() else 0xFF0669DB.toInt())
            h.root.isSelected = place >= 0
            h.root.background = pressable(col(if (place >= 0) R.color.accent_soft else R.color.card), 16, col(if (place >= 0) R.color.accent else R.color.line))
            h.more.visibility = if (c == null) View.VISIBLE else View.INVISIBLE
            h.root.setOnClickListener { if (chosen == null) open(d) else toggle(d) }
            h.root.setOnLongClickListener { if (chosen == null) choose(listOf(d)) else toggle(d); true }
            h.more.setOnClickListener { options(it, d) }
        }
    }
}
