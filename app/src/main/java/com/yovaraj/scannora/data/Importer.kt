package com.yovaraj.scannora.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import com.yovaraj.scannora.core.Native
import java.io.File
import java.io.IOException

/** Brings photos and PDFs into a document. */
object Importer {
    private const val MAX_SIDE = 5000

    /**
     * Runs in the background. [done] gets the number of pages added and of files that failed.
     * With [cards], every two pictures become the front and back of one ID card.
     */
    fun add(c: Context, d: Doc, uris: List<Uri>, cards: Boolean = false, done: (Int, Int) -> Unit) {
        val cr = c.applicationContext.contentResolver
        val filter = Prefs.filter
        // Access to picked files normally ends when their screen closes. Hold on to it until all are read.
        val held = uris.filter { runCatching { cr.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess }
        Store.background {
            var added = 0
            var failed = 0
            var card: Page? = null
            for (uri in uris) {
                try {
                    val type = cr.getType(uri) ?: ""
                    if (type == "application/pdf" || uri.path?.endsWith(".pdf", true) == true) {
                        added += pdf(cr, d, uri)
                    } else {
                        val open = card
                        if (!cards) {
                            val p = Page(filter = filter)
                            p.quad = photo(cr, uri, type, Store.source(d, p))
                            attach(d, p)
                            added++
                        } else if (open == null) {
                            val p = Page(filter = filter, sides = mutableListOf(Side(located = true)))
                            p.sides[0].quad = photo(cr, uri, type, Store.source(d, p, 0))
                            card = p
                            added++
                        } else {
                            val back = Side(located = true)
                            back.quad = photo(cr, uri, type, Store.source(d, open, 1))
                            open.sides += back
                            attach(d, open)
                            card = null
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("Scannora", "Import failed", e)
                    failed++
                } catch (e: OutOfMemoryError) {
                    failed++
                }
            }
            card?.let { attach(d, it) }
            held.forEach { runCatching { cr.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
            Store.main { done(added, failed) }
        }
    }

    /** Store a picture as [f] and find the sheet in it. */
    private fun photo(cr: ContentResolver, uri: Uri, type: String, f: File): FloatArray? {
        f.parentFile?.mkdirs()
        if (type == "image/jpeg") {
            // Keep the original bytes, so nothing is lost by compressing twice.
            cr.openInputStream(uri)?.use { i -> f.outputStream().use { i.copyTo(it) } } ?: throw IOException("Can't open")
            try {
                return Native.detect(f.path, null)?.copyOf(8)
            } catch (e: IOException) {
                // A kind of JPEG the engine can't open. Let Android read it instead.
            }
        }
        val b = decode(cr, uri)
        write(b, f)
        b.recycle()
        return Native.detect(f.path, null)?.copyOf(8)
    }

    /** Any picture the phone can read, upright and no larger than [side]. */
    fun decode(cr: ContentResolver, uri: Uri, side: Int = MAX_SIDE): Bitmap {
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, uri)) { dec, info, _ ->
                dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val long = maxOf(info.size.width, info.size.height)
                if (long > side) {
                    dec.setTargetSize(
                        (info.size.width.toLong() * side / long).toInt().coerceAtLeast(1),
                        (info.size.height.toLong() * side / long).toInt().coerceAtLeast(1),
                    )
                }
            }
        }
        val bytes = cr.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("Can't open")
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        o.inJustDecodeBounds = false
        o.inSampleSize = 1
        while (maxOf(o.outWidth, o.outHeight) / o.inSampleSize > side) o.inSampleSize *= 2
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: throw IOException("Not a picture")
        return upright(b, ExifInterface(bytes.inputStream()))
    }

    /** Turn a picture the way its camera tag says. */
    fun upright(b: Bitmap, tag: ExifInterface): Bitmap {
        val m = Matrix()
        when (tag.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            2 -> m.postScale(-1f, 1f)
            3 -> m.postRotate(180f)
            4 -> m.postScale(1f, -1f)
            5 -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            6 -> m.postRotate(90f)
            7 -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            8 -> m.postRotate(270f)
            else -> return b
        }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private fun write(b: Bitmap, f: File) {
        // JPEG has no transparency, so put see-through pictures on white paper.
        val flat = if (b.hasAlpha()) {
            Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
                android.graphics.Canvas(it).drawBitmap(b, 0f, 0f, null)
            }
        } else {
            b
        }
        f.outputStream().use { if (!flat.compress(Bitmap.CompressFormat.JPEG, 96, it)) throw IOException("Can't store") }
        if (flat !== b) flat.recycle()
    }

    private fun pdf(cr: ContentResolver, d: Doc, uri: Uri): Int {
        // PdfRenderer needs a real file; some apps hand over a stream only.
        val tmp = File(Store.dir(d), "import.pdf")
        tmp.parentFile?.mkdirs()
        try {
            cr.openInputStream(uri)?.use { i -> tmp.outputStream().use { i.copyTo(it) } } ?: throw IOException("Can't open")
            val fd = android.os.ParcelFileDescriptor.open(tmp, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            PdfRenderer(fd).use { r ->
                for (i in 0 until r.pageCount) {
                    r.openPage(i).use { page ->
                        val k = (3000f / maxOf(page.width, page.height)).coerceAtMost(300f / 72f)
                        val b = Bitmap.createBitmap(
                            (page.width * k).toInt().coerceAtLeast(1), (page.height * k).toInt().coerceAtLeast(1),
                            Bitmap.Config.ARGB_8888,
                        )
                        b.eraseColor(Color.WHITE)
                        page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        val p = Page(filter = Filter.ORIGINAL)
                        write(b, Store.source(d, p))
                        b.recycle()
                        attach(d, p)
                    }
                }
                return r.pageCount
            }
        } finally {
            tmp.delete()
        }
    }

    private fun attach(d: Doc, p: Page) = Store.main {
        d.pages += p
        Store.save(d)
        Store.process(d, p)
    }
}
