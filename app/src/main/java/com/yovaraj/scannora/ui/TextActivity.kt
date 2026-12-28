package com.yovaraj.scannora.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import com.yovaraj.scannora.R
import com.yovaraj.scannora.data.Doc
import com.yovaraj.scannora.data.Store

/** Text read from one page, or from the whole document. */
class TextActivity : Screen() {
    private lateinit var body: TextView
    private var text = ""

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val doc = Store.doc(intent.getStringExtra(ScanActivity.DOC)) ?: return finish()
        val one = doc.page(intent.getStringExtra(ScanActivity.PAGE))
        val pages = if (one != null) listOf(one) else doc.pages.toList()
        val title = label(getString(R.string.text), 18f, bold = true)
        body = label(getString(R.string.reading), 16f).apply {
            setTextIsSelectable(true)
            setPadding(dp(20), dp(16), dp(20), dp(32))
            setLineSpacing(0f, 1.25f)
        }
        show(column {
            setBackgroundColor(col(R.color.bg))
            addView(bar(
                title,
                iconButton(R.drawable.ic_copy, R.string.copy) {
                    if (text.isEmpty()) return@iconButton
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(doc.title, text))
                    toast(R.string.copied)
                },
                iconButton(R.drawable.ic_share, R.string.share) {
                    if (text.isEmpty()) return@iconButton
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, doc.title).putExtra(Intent.EXTRA_TEXT, text), null))
                },
            ), lin(MATCH, WRAP))
            addView(ScrollView(context).apply { addView(body) }, lin(MATCH, 0, 1f))
        })
        read(doc, pages.map { it.id })
    }

    private fun read(doc: Doc, ids: List<String>) {
        Thread({
            val out = StringBuilder()
            val r = runCatching {
                ids.forEachIndexed { i, id ->
                    if (isDestroyed) return@Thread
                    val p = doc.page(id) ?: return@forEachIndexed
                    val t = p.plain ?: Store.plainText(Store.wordsNow(doc, p).toString())
                    if (ids.size > 1) out.append(getString(R.string.page_n, i + 1)).append("\n")
                    out.append(t.ifEmpty { getString(R.string.no_text) }).append("\n\n")
                }
            }
            Store.main {
                if (isDestroyed) return@main
                r.onSuccess { text = out.trim().toString(); body.text = text }
                    .onFailure { body.text = getString(R.string.read_failed, it.message ?: "") }
            }
        }, "read").start()
    }
}
