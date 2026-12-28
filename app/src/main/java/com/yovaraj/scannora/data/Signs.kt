package com.yovaraj.scannora.data

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import com.yovaraj.scannora.core.Native
import java.io.File
import java.io.IOException

/** Signatures made from a picture. Kept in private storage; marks point to them by name. */
object Signs {
    private const val READ_SIDE = 2000
    private const val KEEP_SIDE = 1200

    private lateinit var dir: File
    private val open = HashMap<String, Bitmap>()

    fun init(c: Context) {
        dir = File(c.filesDir, "signs")
    }

    /** Pictures no page and no saved signature uses any more. Only safe before anything is open. */
    fun tidy(used: Set<String>) {
        dir.listFiles()?.filter { it.name !in used }?.forEach { it.delete() }
    }

    fun read(cr: ContentResolver, uri: Uri): Bitmap = Importer.decode(cr, uri, READ_SIDE)

    /** Only the ink, cropped to its own box, or null when there is no writing. Slow. */
    fun inkOnly(b: Bitmap): Bitmap? {
        // See-through pictures are judged as they would look on paper.
        val flat = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        flat.eraseColor(Color.WHITE)
        Canvas(flat).drawBitmap(b, 0f, 0f, null)
        val px = IntArray(b.width * b.height)
        flat.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        flat.recycle()
        val box = Native.inkOnly(px, b.width, b.height) ?: return null
        val (l, t, r, bottom) = box
        return Bitmap.createBitmap(px, t * b.width + l, b.width, r - l, bottom - t, Bitmap.Config.ARGB_8888)
    }

    /** Store a picture and make a signature that can be placed at any size. */
    fun toMark(b: Bitmap): Mark {
        val k = KEEP_SIDE.toFloat() / maxOf(b.width, b.height)
        val small = if (k < 1f) {
            Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true)
        } else {
            b
        }
        val name = newId()
        dir.mkdirs()
        File(dir, name).outputStream().use {
            val kind = if (small.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            if (!small.compress(kind, 93, it)) throw IOException("Can't store the signature")
        }
        val aspect = b.height.toFloat() / b.width
        return Mark(
            MarkType.SIGN, 0xFF082653.toInt(), 0.3f / aspect.coerceAtLeast(1f), floatArrayOf(0.5f, 0.5f),
            aspect = aspect, image = name,
        )
    }

    @Synchronized
    fun picture(name: String): Bitmap? = open[name] ?: BitmapFactory.decodeFile(File(dir, name).path)?.also {
        // Smooth when drawn small.
        it.setHasMipMap(true)
        open[name] = it
    }
}
