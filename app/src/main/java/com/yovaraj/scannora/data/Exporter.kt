package com.yovaraj.scannora.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.yovaraj.scannora.core.Native
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class Format(val ext: String, val mime: String) {
    PDF("pdf", "application/pdf"), PNG("png", "image/png"), JPEG("jpg", "image/jpeg")
}

class ExportOptions(
    var name: String,
    var format: Format = Format.PDF,
    var separate: Boolean = false,
    var grey: Boolean = false,
    var quality: Int = Prefs.quality,
    var searchable: Boolean = Prefs.ocr,
)

/** Builds finished files from a document. Everything here is slow, so call it in the background. */
object Exporter {
    @Synchronized
    fun make(c: Context, d: Doc, pages: List<Page>, o: ExportOptions, progress: (Int) -> Unit): List<File> {
        if (pages.isEmpty()) throw IOException("There are no pages to save")
        val out = File(c.cacheDir, "export").apply { deleteRecursively(); mkdirs() }
        val work = File(c.cacheDir, "work").apply { deleteRecursively(); mkdirs() }
        // The sheet may still be being found in a photo taken a moment ago.
        var waited = 0
        while (pages.any { !it.located && !it.error } && waited < 60_000) {
            Thread.sleep(100)
            waited += 100
        }
        val name = cleanName(o.name)
        val digits = pages.size.toString().length.coerceAtLeast(2)
        val file = { i: Int ->
            val n = (i + 1).toString().padStart(digits, '0')
            File(out, if (pages.size == 1) "$name.${o.format.ext}" else "$name $n.${o.format.ext}")
        }
        try {
            if (o.format != Format.PDF) {
                return pages.mapIndexed { i, p ->
                    progress(i)
                    file(i).also { picture(d, p, o, it) }
                }
            }
            val specs = pages.mapIndexed { i, p ->
                progress(i)
                val jpeg = File(work, "$i.jpg")
                picture(d, p, o, jpeg)
                JSONObject().put("jpeg", jpeg.path)
                    .put("w_mm", d.sheet(p).w.toDouble()).put("h_mm", d.sheet(p).h.toDouble())
                    .put("lines", if (o.searchable) Store.wordsNow(d, p).getJSONArray("lines") else JSONArray())
            }
            if (o.separate && pages.size > 1) {
                return specs.mapIndexed { i, s -> file(i).also { pdf(it, "$name ${i + 1}", d, listOf(s)) } }
            }
            return listOf(File(out, "$name.pdf").also { pdf(it, name, d, specs) })
        } finally {
            work.deleteRecursively()
        }
    }

    private fun pdf(f: File, title: String, d: Doc, pages: List<JSONObject>) {
        val date = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        Native.writePdf(
            JSONObject().put("out", f.path).put("title", title).put("date", "D:" + date.format(Date(d.created)))
                .put("pages", JSONArray(pages)).toString()
        )
    }

    /** One page at full quality, with its marks drawn in. */
    private fun picture(d: Doc, p: Page, o: ExportOptions, out: File) {
        val png = o.format == Format.PNG
        val src = Store.source(d, p, 0).path
        val side = d.maxSide(p)
        if (p.marks.isEmpty()) {
            Native.render(src, out.path, Store.recipe(d, p, side, o.quality, o.grey, png))
            return
        }
        val clean = File(out.path + ".base")
        Native.render(src, clean.path, Store.recipe(d, p, side, 98, o.grey))
        // A grey page must be opened as a colour picture, or ink colours would be lost.
        val opt = BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val b = BitmapFactory.decodeFile(clean.path, opt) ?: throw IOException("Can't open the page")
        clean.delete()
        MarkPainter.draw(Canvas(b), b.width.toFloat(), b.height.toFloat(), p.marks)
        val kind = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        out.outputStream().use { if (!b.compress(kind, o.quality, it)) throw IOException("Can't save the page") }
        b.recycle()
    }

    fun cleanName(s: String) = s.replace(':', '.').replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim().trim('.').take(80).ifEmpty { "Scan" }

    /** Copy to the phone's Documents/Scannora folder, where any file manager can find it. */
    fun saveToPhone(c: Context, files: List<File>, mime: String): Uri {
        var last: Uri? = null
        for (f in files) {
            if (Build.VERSION.SDK_INT >= 29) {
                val cr = c.contentResolver
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/Scannora")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = cr.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v)
                    ?: throw IOException("The phone refused the file")
                try {
                    cr.openOutputStream(uri)?.use { o -> f.inputStream().use { it.copyTo(o) } }
                        ?: throw IOException("The phone refused the file")
                    cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) {
                    cr.delete(uri, null, null)
                    throw e
                }
                last = uri
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Scannora")
                dir.mkdirs()
                var to = File(dir, f.name)
                var n = 1
                while (to.exists()) to = File(dir, "${f.nameWithoutExtension} (${n++}).${f.extension}")
                f.copyTo(to)
                android.media.MediaScannerConnection.scanFile(c, arrayOf(to.path), arrayOf(mime), null)
                last = shareUri(c, to)
            }
        }
        return last!!
    }

    fun shareUri(c: Context, f: File): Uri = FileProvider.getUriForFile(c, c.packageName + ".files", f)
}
