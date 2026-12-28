package com.yovaraj.scannora.core

import java.io.IOException
import java.nio.ByteBuffer

/** The Rust image engine. See `rust/src/jni_api.rs` for the other side. */
object Native {
    init {
        System.loadLibrary("scannora_core")
    }

    /** Values of the first element returned by [analyse]. Must match `State` in `track.rs`. */
    const val SEARCHING = 0
    const val SETTLING = 1
    const val CAPTURE = 2
    const val NEXT_PAGE = 3
    const val LEVEL = 4

    @JvmStatic external fun newSession(): Long
    @JvmStatic external fun freeSession(session: Long)
    @JvmStatic external fun resetSession(session: Long)
    @JvmStatic external fun captured(session: Long)

    /** Returns [state, progress, found, x0, y0 .. x3, y3, paper, glare, sharpness]. */
    @JvmStatic
    @Throws(IOException::class)
    external fun analyse(
        session: Long,
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        yStride: Int, uvStride: Int, uvStep: Int,
        width: Int, height: Int, degrees: Int,
        level: Boolean, auto: Boolean, card: Boolean, now: Long,
    ): FloatArray

    /** Corners (0..1, clockwise from the top left) plus confidence, or null when no sheet is found. */
    @JvmStatic
    @Throws(IOException::class)
    external fun detect(path: String, hint: FloatArray?): FloatArray?

    /** Crop, flatten and clean a photo. Returns width shl 16 or height. */
    @JvmStatic
    @Throws(IOException::class)
    external fun render(src: String, out: String, recipe: String): Long

    /**
     * Make everything but the ink see-through in these ARGB pixels. Returns the box around the ink
     * (left, top, right, bottom), or null when there is no writing.
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun inkOnly(pixels: IntArray, width: Int, height: Int): IntArray?

    @JvmStatic external fun ocrReady(): Boolean

    @JvmStatic
    @Throws(IOException::class)
    external fun ocrLoad(detection: ByteArray, recognition: ByteArray)

    @JvmStatic
    @Throws(IOException::class)
    external fun ocr(path: String): String

    @JvmStatic
    @Throws(IOException::class)
    external fun writePdf(spec: String)
}
