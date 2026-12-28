package com.yovaraj.scannora.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class Filter(val id: String) { COLOR("color"), GREY("grey"), BW("bw"), ORIGINAL("original");
    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: COLOR
    }
}

/** Sizes in millimetres. AUTO keeps the sheet's own shape. */
enum class Paper(val id: String, val label: String, val w: Float, val h: Float) {
    A4("a4", "A4", 210f, 297f),
    A3("a3", "A3", 297f, 420f),
    A5("a5", "A5", 148f, 210f),
    B5("b5", "B5", 176f, 250f),
    LETTER("letter", "Letter", 215.9f, 279.4f),
    LEGAL("legal", "Legal", 215.9f, 355.6f),
    CARD("card", "ID card", 53.98f, 85.6f),
    AUTO("auto", "Auto", 0f, 0f);

    /** Longest side in pixels at 300 dpi. */
    val maxSide: Int
        get() = when (this) {
            AUTO -> 3508
            CARD -> 2022 // 600 dpi: small print on cards needs it
            else -> (h / 25.4f * 300f).toInt()
        }

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: A4
    }
}

enum class MarkType { PEN, MARKER, ARROW, BOX, COVER, TEXT, SIGN }

/**
 * Something drawn on a page. Points are 0..1 page coordinates; sizes are fractions of the page's
 * short side, so marks keep their shape at any resolution.
 */
class Mark(
    val type: MarkType,
    var color: Int,
    var size: Float,
    var pts: FloatArray = FloatArray(0),
    var text: String = "",
    /** Signature strokes, 0..1 inside the signature's own box. */
    val strokes: List<FloatArray> = emptyList(),
    /** Height divided by width of a signature. */
    val aspect: Float = 1f,
    /** Quarter turns clockwise. */
    var turn: Int = 0,
    /** A signature made from a picture: its name in [Signs]. Empty for a drawn one. */
    val image: String = "",
) {
    fun copy() = Mark(type, color, size, pts.copyOf(), text, strokes, aspect, turn, image)

    fun turned() {
        for (i in 0 until pts.size / 2) {
            val x = pts[i * 2]
            pts[i * 2] = 1f - pts[i * 2 + 1]
            pts[i * 2 + 1] = x
        }
        turn = (turn + 1) % 4
    }

    fun toJson(): JSONObject = JSONObject()
        .put("type", type.name).put("color", color).put("size", size.toDouble())
        .put("pts", pts.json()).put("text", text).put("aspect", aspect.toDouble()).put("turn", turn).put("image", image)
        .put("strokes", JSONArray().also { a -> strokes.forEach { a.put(it.json()) } })

    companion object {
        fun from(o: JSONObject) = Mark(
            MarkType.valueOf(o.getString("type")), o.getInt("color"), o.getDouble("size").toFloat(),
            o.getJSONArray("pts").floats(), o.optString("text"),
            o.optJSONArray("strokes")?.let { a -> List(a.length()) { a.getJSONArray(it).floats() } } ?: emptyList(),
            o.optDouble("aspect", 1.0).toFloat(), o.optInt("turn"), o.optString("image"),
        )
    }
}

/** One side of an ID card, cropped from its own photo. */
class Side(var quad: FloatArray? = null, var turn: Int = 0, @Volatile var located: Boolean = false) {
    fun toJson(): JSONObject = JSONObject().put("quad", quad?.json() ?: JSONObject.NULL).put("turn", turn).put("located", located)

    companion object {
        fun from(o: JSONObject) = Side(o.optJSONArray("quad")?.floats(), o.optInt("turn"), o.optBoolean("located", true))
    }
}

class Page(
    val id: String = newId(),
    /** Null means the whole photo. */
    var quad: FloatArray? = null,
    var rotation: Int = 0,
    var filter: Filter = Filter.COLOR,
    var brightness: Int = 0,
    var contrast: Int = 0,
    var sharpness: Int = 0,
    val marks: MutableList<Mark> = mutableListOf(),
    /** Recognised text for search. Null until the page has been read. */
    var plain: String? = null,
    /** Goes up whenever the picture has to be rendered again. */
    @Volatile var version: Int = 1,
    /** False while the sheet still has to be found in the photo. */
    @Volatile var located: Boolean = true,
    var error: Boolean = false,
    /** Front and back of an ID card, laid out together on this page. Empty for ordinary pages. */
    val sides: MutableList<Side> = mutableListOf(),
) {
    val isCard get() = sides.isNotEmpty()

    /** The same page under a new name, for another document. */
    fun twin() = from(JSONObject(toJson().toString()).put("id", newId()))

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("quad", quad?.json() ?: JSONObject.NULL).put("rotation", rotation)
        .put("filter", filter.id).put("brightness", brightness).put("contrast", contrast)
        .put("sharpness", sharpness).put("version", version).put("located", located)
        .put("plain", plain ?: JSONObject.NULL)
        .put("marks", JSONArray().also { a -> marks.forEach { a.put(it.toJson()) } })
        .put("sides", JSONArray().also { a -> sides.forEach { a.put(it.toJson()) } })

    companion object {
        fun from(o: JSONObject) = Page(
            o.getString("id"), o.optJSONArray("quad")?.floats(), o.optInt("rotation"),
            Filter.of(o.optString("filter")), o.optInt("brightness"), o.optInt("contrast"),
            o.optInt("sharpness"),
            o.optJSONArray("marks")?.let { a -> MutableList(a.length()) { Mark.from(a.getJSONObject(it)) } }
                ?: mutableListOf(),
            if (o.isNull("plain")) null else o.optString("plain"),
            o.optInt("version", 1), o.optBoolean("located", true),
            sides = o.optJSONArray("sides")?.let { a -> MutableList(a.length()) { Side.from(a.getJSONObject(it)) } }
                ?: mutableListOf(),
        )
    }
}

class Doc(
    val id: String = newId(),
    var title: String,
    val created: Long = System.currentTimeMillis(),
    var modified: Long = created,
    var folder: String = "",
    var star: Boolean = false,
    var paper: Paper = Paper.A4,
    val pages: MutableList<Page> = mutableListOf(),
) {
    fun page(id: String?) = pages.firstOrNull { it.id == id }

    /** Paper for a page. Both sides of a card need a real sheet around them. */
    fun sheet(p: Page) = if (p.isCard && paper.w < 100f) Paper.A4 else paper

    /** Longest side in pixels for saving. Small print on cards needs more than 300 dpi. */
    fun maxSide(p: Page) = if (p.isCard) (sheet(p).h / 25.4f * 400f).toInt().coerceAtMost(5000) else paper.maxSide

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("title", title).put("created", created).put("modified", modified)
        .put("folder", folder).put("star", star).put("paper", paper.id)
        .put("pages", JSONArray().also { a -> pages.forEach { a.put(it.toJson()) } })

    companion object {
        fun from(o: JSONObject) = Doc(
            o.getString("id"), o.getString("title"), o.getLong("created"), o.getLong("modified"),
            o.optString("folder"), o.optBoolean("star"), Paper.of(o.optString("paper")),
            o.getJSONArray("pages").let { a -> MutableList(a.length()) { Page.from(a.getJSONObject(it)) } },
        )
    }
}

fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(16)

fun FloatArray.json() = JSONArray().also { a -> forEach { a.put(it.toDouble()) } }

fun JSONArray.floats() = FloatArray(length()) { getDouble(it).toFloat() }
