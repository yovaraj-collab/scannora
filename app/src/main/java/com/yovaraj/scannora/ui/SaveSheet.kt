package com.yovaraj.scannora.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.util.Log
import android.view.View
import android.widget.CheckBox
import com.yovaraj.scannora.R
import com.yovaraj.scannora.data.Doc
import com.yovaraj.scannora.data.ExportOptions
import com.yovaraj.scannora.data.Exporter
import com.yovaraj.scannora.data.Format
import com.yovaraj.scannora.data.Paper
import com.yovaraj.scannora.data.Prefs
import com.yovaraj.scannora.data.Store
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Choosing how to save, then saving, sharing or printing. */
class SaveSheet(private val a: Activity, private val d: Doc) {
    private val opt = ExportOptions(d.title)

    fun open() {
        a.sheet(a.getString(R.string.save)) { s ->
            val name = a.field(opt.name, a.getString(R.string.file_name))
            val split = a.choices(listOf(false to a.getString(R.string.one_pdf), true to a.getString(R.string.split_pdf)), opt.separate) { opt.separate = it }
            val search = CheckBox(a).apply {
                setText(R.string.searchable)
                isChecked = opt.searchable
                minHeight = a.dp(48)
                setTextColor(a.col(R.color.ink))
                setOnCheckedChangeListener { _, on -> opt.searchable = on }
            }
            fun sync() {
                val pdf = opt.format == Format.PDF
                split.visibility = if (pdf && d.pages.size > 1) View.VISIBLE else View.GONE
                search.visibility = if (pdf) View.VISIBLE else View.GONE
            }
            val gap = lin(MATCH, WRAP) { topMargin = a.dp(14) }
            addView(name, lin(MATCH, WRAP))
            addView(a.choices(listOf(Format.PDF to "PDF", Format.PNG to "PNG", Format.JPEG to "JPG"), opt.format) { opt.format = it; sync() }, gap)
            addView(split, lin(MATCH, WRAP) { topMargin = a.dp(8) })
            addView(a.label(a.getString(R.string.paper), 14f, a.col(R.color.soft)), lin(MATCH, WRAP) { topMargin = a.dp(14); bottomMargin = a.dp(6) })
            addView(a.choices(Paper.entries.map { it to if (it == Paper.AUTO) a.getString(R.string.paper_auto) else it.label }, d.paper) { size(it) }, lin(MATCH, WRAP))
            addView(a.label(a.getString(R.string.colours), 14f, a.col(R.color.soft)), lin(MATCH, WRAP) { topMargin = a.dp(14); bottomMargin = a.dp(6) })
            addView(a.choices(listOf(false to a.getString(R.string.as_edited), true to a.getString(R.string.all_grey)), opt.grey) { opt.grey = it }, lin(MATCH, WRAP))
            addView(a.slider(R.drawable.ic_enhance, a.getString(R.string.quality), 30, 100, opt.quality, { "$it%" }) { v, _ -> opt.quality = v }, lin(MATCH, WRAP) { topMargin = a.dp(8) })
            addView(search, lin(MATCH, WRAP))
            sync()
            val go = { then: (List<File>) -> Unit -> opt.name = name.text.toString(); s.dismiss(); run(then) }
            addView(a.row {
                addView(a.button(R.string.share, false, R.drawable.ic_share) { go { share(it) } }, lin(0, WRAP, 1f) { marginEnd = a.dp(12) })
                addView(a.button(R.string.save, true, R.drawable.ic_save) { if (allowed()) go { keep(it) } }, lin(0, WRAP, 1f))
            }, lin(MATCH, WRAP) { topMargin = a.dp(10) })
        }
    }

    /** Paper shape feeds into flattening, so pages are drawn again. */
    private fun size(p: Paper) {
        if (d.paper == p) return
        d.paper = p
        d.pages.forEach { Store.edited(d, it, reread = true) }
    }

    /** Android 8 and 9 need permission to write to shared storage. */
    private fun allowed(): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return true
        val p = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (a.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) return true
        a.requestPermissions(arrayOf(p), 1)
        return false
    }

    private fun run(then: (List<File>) -> Unit) {
        val pages = d.pages.toList()
        val text = a.label(a.getString(R.string.preparing), 16f).apply { setPadding(a.dp(24), a.dp(24), a.dp(24), a.dp(24)) }
        val stop = AtomicBoolean()
        val wait = AlertDialog.Builder(a).setView(text).setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> stop.set(true) }.show()
        Thread({
            val r = runCatching {
                Exporter.make(a.applicationContext, d, pages, opt) { i ->
                    if (stop.get()) throw CancellationException()
                    Store.main { text.text = a.getString(R.string.preparing_page, i + 1, pages.size) }
                }
            }
            Store.main {
                if (a.isDestroyed || stop.get()) return@main
                wait.dismiss()
                r.onSuccess(then).onFailure { fail(it) }
            }
        }, "export").start()
    }

    private fun fail(e: Throwable) {
        Log.e("Scannora", "Export failed", e)
        a.toast(a.getString(R.string.save_failed, e.message ?: e.javaClass.simpleName), true)
    }

    private fun keep(files: List<File>) {
        val mime = opt.format.mime
        Thread {
            val r = runCatching { Exporter.saveToPhone(a.applicationContext, files, mime) }
            Store.main {
                if (a.isDestroyed) return@main
                r.onFailure { fail(it) }.onSuccess { uri -> saved(files, uri, mime) }
            }
        }.start()
    }

    private fun saved(files: List<File>, uri: Uri, mime: String) {
        val what = if (files.size == 1) files[0].name else a.resources.getQuantityString(R.plurals.files, files.size, files.size)
        AlertDialog.Builder(a).setTitle(R.string.saved)
            .setMessage(a.getString(R.string.saved_where, what))
            .setPositiveButton(R.string.ok, null)
            .setNeutralButton(R.string.share) { _, _ -> share(files) }
            .setNegativeButton(R.string.open) { _, _ ->
                try {
                    a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (e: ActivityNotFoundException) {
                    a.toast(R.string.no_app)
                }
            }.show()
    }

    private fun share(files: List<File>) {
        val uris = ArrayList(files.map { Exporter.shareUri(a, it) })
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        i.type = opt.format.mime
        i.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val own = arrayOf(ComponentName(a, HomeActivity::class.java))
        a.startActivity(Intent.createChooser(i, a.getString(R.string.share)).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, own))
    }

    fun print() = run { files ->
        val f = files[0]
        a.getSystemService(PrintManager::class.java).print(f.name, object : PrintDocumentAdapter() {
            override fun onLayout(o: PrintAttributes?, n: PrintAttributes?, c: CancellationSignal?, cb: LayoutResultCallback, x: Bundle?) {
                cb.onLayoutFinished(
                    PrintDocumentInfo.Builder(f.name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).setPageCount(d.pages.size).build(),
                    o != n,
                )
            }

            override fun onWrite(p: Array<out PageRange>?, to: ParcelFileDescriptor, c: CancellationSignal?, cb: WriteResultCallback) {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(to).use { o -> f.inputStream().use { it.copyTo(o) } }
                    cb.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    cb.onWriteFailed(e.message)
                }
            }
        }, null)
    }
}
