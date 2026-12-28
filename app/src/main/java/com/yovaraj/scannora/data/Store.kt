package com.yovaraj.scannora.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import com.yovaraj.scannora.core.Native
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * All documents, kept in the app's private storage.
 *
 * Documents are only changed on the main thread. Photos are never altered: every edit is a setting
 * on the page, and the picture is rendered again from the original photo.
 */
object Store {
    private const val TAG = "Scannora"

    private lateinit var app: Context
    private lateinit var root: File
    private val ui = Handler(Looper.getMainLooper())
    private val renders = Executors.newSingleThreadExecutor()
    private val reads = Executors.newSingleThreadExecutor { r ->
        Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "ocr")
    }
    private val listeners = LinkedHashSet<() -> Unit>()
    val docs = mutableListOf<Doc>()

    /** Reading text is heavy, so it waits while the camera is open. */
    var paused = false
        set(v) {
            field = v
            if (!v && ::app.isInitialized) docs.forEach { d -> d.pages.forEach { read(d, it) } }
        }

    fun init(c: Context) {
        var skipped = false
        app = c.applicationContext
        root = File(app.filesDir, "docs").apply { mkdirs() }
        root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            // Left behind when scanning was closed before the first page was taken.
            if (dir.list { _, n -> n.startsWith("doc.json") || n.endsWith(".src.jpg") }.isNullOrEmpty()) {
                dir.deleteRecursively()
                return@forEach
            }
            try {
                val doc = Doc.from(JSONObject(String(AtomicFile(File(dir, "doc.json")).readFully())))
                docs += doc
            } catch (e: Exception) {
                Log.w(TAG, "Skipping unreadable document ${dir.name}", e)
                skipped = true
            }
        }
        if (!skipped) {
            val marks = docs.flatMap { d -> d.pages.flatMap { it.marks } } + Prefs.signatures
            Signs.tidy(marks.map { it.image }.toSet())
        }
        // Finish anything that was cut short when the app last closed.
        docs.forEach { d -> d.pages.forEach { if (!it.located || !file(d, it).exists()) process(d, it) else read(d, it) } }
    }

    fun doc(id: String?) = docs.firstOrNull { it.id == id }

    fun observe(l: () -> Unit) { listeners += l }
    fun unobserve(l: () -> Unit) { listeners -= l }
    private fun changed() = listeners.toList().forEach { it() }

    fun dir(d: Doc) = File(root, d.id)
    fun source(d: Doc, p: Page) = File(dir(d), "${p.id}.src.jpg")
    fun source(d: Doc, p: Page, side: Int) = if (p.isCard) File(dir(d), "${p.id}-$side.src.jpg") else source(d, p)
    fun file(d: Doc, p: Page) = File(dir(d), "${p.id}_${p.version}.jpg")

    /** The picture on screen is also the one that gets read, and print on a card is tiny. */
    private fun previewSide(p: Page) = if (p.isCard) 2800 else 2000
    private fun words(d: Doc, p: Page) = File(dir(d), "${p.id}.ocr")

    /** The newest finished picture of a page, which may be one edit behind. */
    fun shown(d: Doc, p: Page): File? {
        val now = file(d, p)
        if (now.exists()) return now
        return dir(d).listFiles { f -> f.name.startsWith("${p.id}_") && f.name.endsWith(".jpg") }
            ?.maxByOrNull { it.lastModified() }
    }

    fun create(title: String): Doc {
        val d = Doc(title = title, paper = Prefs.paper)
        dir(d).mkdirs()
        docs += d
        return d
    }

    fun save(d: Doc) {
        d.modified = System.currentTimeMillis()
        write(d)
        changed()
    }

    private fun write(d: Doc) {
        if (doc(d.id) == null) return
        dir(d).mkdirs()
        val f = AtomicFile(File(dir(d), "doc.json"))
        val out = f.startWrite()
        try {
            out.write(d.toJson().toString().toByteArray())
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            Log.e(TAG, "Couldn't save ${d.id}", e)
        }
    }

    /**
     * Join documents into a new one, in the given order. The originals stay as they are.
     * [done] gets the new document, or null when it couldn't be stored.
     */
    fun merge(from: List<Doc>, title: String, done: (Doc?) -> Unit) {
        val d = Doc(title = title, paper = from[0].paper, folder = from[0].folder)
        val copies = ArrayList<Pair<File, File>>()
        for (o in from) for (p in o.pages) {
            val t = p.twin()
            d.pages += t
            val shots = if (p.isCard) p.sides.indices.map { source(o, p, it) to source(d, t, it) } else listOf(source(o, p) to source(d, t))
            copies += shots
            // On other paper the page has to be drawn again anyway.
            if (o.paper == d.paper) copies += file(o, p) to file(d, t)
            copies += words(o, p) to words(d, t)
        }
        renders.execute {
            val ok = runCatching {
                dir(d).mkdirs()
                copies.forEach { (a, b) -> if (a.exists()) a.copyTo(b) else if (a.name.endsWith(".src.jpg")) throw java.io.IOException("Missing ${a.name}") }
            }.onFailure { Log.e(TAG, "Merge failed", it); dir(d).deleteRecursively() }.isSuccess
            ui.post {
                if (ok) {
                    docs += d
                    save(d)
                    d.pages.forEach { if (!it.located || !file(d, it).exists()) process(d, it) else read(d, it) }
                }
                done(if (ok) d else null)
            }
        }
    }

    fun delete(d: Doc) {
        docs -= d
        renders.execute { dir(d).deleteRecursively() }
        changed()
    }

    fun delete(d: Doc, p: Page) {
        d.pages -= p
        clean(d, p, all = true)
        save(d)
    }

    private fun clean(d: Doc, p: Page, all: Boolean) {
        val keep = file(d, p).name
        dir(d).listFiles { f -> f.name.startsWith(p.id) }?.forEach {
            if (all || (it.name.startsWith("${p.id}_") && it.name != keep)) it.delete()
        }
    }

    /** The picture must be made again. [reread] when the words have moved. */
    fun edited(d: Doc, p: Page, reread: Boolean) {
        p.version++
        p.error = false
        if (reread) {
            p.plain = null
            words(d, p).delete()
        }
        save(d)
        process(d, p)
    }

    fun recipe(d: Doc, p: Page, side: Int, quality: Int, grey: Boolean = false, png: Boolean = false): String = JSONObject()
        .put("quad", p.quad?.json() ?: JSONObject.NULL)
        .put("rotation", p.rotation)
        .put("filter", if (grey && p.filter != Filter.BW) Filter.GREY.id else p.filter.id)
        .put("brightness", p.brightness).put("contrast", p.contrast).put("sharpness", p.sharpness)
        .put("paper_w", d.sheet(p).w.toDouble()).put("paper_h", d.sheet(p).h.toDouble())
        .put("max_side", side).put("quality", quality).put("png", png)
        .put("cards", JSONArray().also { a ->
            p.sides.forEachIndexed { i, s ->
                a.put(JSONObject().put("src", source(d, p, i).path).put("quad", s.quad?.json() ?: JSONObject.NULL).put("turn", s.turn))
            }
        })
        .toString()

    /** Find the sheet if needed, then render the page in the background. */
    fun process(d: Doc, p: Page) {
        val version = p.version
        val src = source(d, p, 0).path
        // Photos in which the sheet still has to be found, each with a first guess and where to put the answer.
        val open: List<Triple<File, FloatArray?, (FloatArray?) -> Unit>> = when {
            p.located -> emptyList()
            !p.isCard -> listOf(Triple(source(d, p), p.quad) { q -> p.quad = q })
            else -> p.sides.withIndex().filter { !it.value.located }
                .map { (i, s) -> Triple(source(d, p, i), s.quad) { q -> s.quad = q; s.located = true } }
        }
        renders.execute {
            if (version != p.version) return@execute
            try {
                val found = open.map { (f, hint) -> Native.detect(f.path, hint)?.copyOf(8) ?: hint }
                ui.post {
                    if (version != p.version || d.page(p.id) !== p) return@post
                    if (!p.located) {
                        open.forEachIndexed { i, (_, _, put) -> put(found[i]) }
                        p.located = true
                        write(d)
                    }
                    val recipe = recipe(d, p, previewSide(p), 90)
                    val out = file(d, p)
                    renders.execute { draw(d, p, version, src, out, recipe) }
                }
            } catch (e: Exception) {
                failed(p, e)
            }
        }
    }

    private fun draw(d: Doc, p: Page, version: Int, src: String, out: File, recipe: String) {
        if (version != p.version) return
        try {
            val tmp = File(out.path + ".tmp")
            Native.render(src, tmp.path, recipe)
            if (!tmp.renameTo(out)) throw java.io.IOException("Couldn't store the page")
            ui.post {
                if (d.page(p.id) !== p) return@post
                if (version == p.version) clean(d, p, all = false)
                changed()
                read(d, p)
            }
        } catch (e: Exception) {
            failed(p, e)
        }
    }

    private fun failed(p: Page, e: Exception) {
        Log.e(TAG, "Page ${p.id} failed", e)
        ui.post { p.error = true; changed() }
    }

    private fun read(d: Doc, p: Page) {
        if (paused || !Prefs.ocr || p.plain != null || !file(d, p).exists()) return
        val version = p.version
        reads.execute {
            if (paused || p.plain != null || version != p.version) return@execute
            try {
                val json = recognise(d, p, version)
                ui.post { if (version == p.version && d.page(p.id) === p) keep(d, p, json) }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't read page ${p.id}", e)
            }
        }
    }

    private fun keep(d: Doc, p: Page, json: String) {
        p.plain = plainText(json)
        write(d)
        changed()
    }

    /** Slow. Never call on the main thread. One page at a time, and never the same page twice. */
    @Synchronized
    private fun recognise(d: Doc, p: Page, version: Int): String {
        val done = words(d, p)
        if (done.exists()) return done.readText()
        if (!Native.ocrReady()) {
            val load = { n: String -> app.assets.open("ocr/$n.onnx").use { it.readBytes() } }
            Native.ocrLoad(load("detection"), load("recognition"))
        }
        val json = Native.ocr(file(d, p).path)
        if (version == p.version && d.page(p.id) === p) done.writeText(json)
        return json
    }

    /** Words and positions for a page, reading it now if that hasn't happened yet. Slow. */
    fun wordsNow(d: Doc, p: Page): JSONObject {
        val f = words(d, p)
        if (f.exists()) return JSONObject(f.readText())
        val version = p.version
        val pic = file(d, p)
        if (!pic.exists()) {
            val tmp = File(pic.path + ".words")
            Native.render(source(d, p, 0).path, tmp.path, recipe(d, p, previewSide(p), 90))
            tmp.renameTo(pic)
        }
        val json = recognise(d, p, version)
        ui.post { if (version == p.version && d.page(p.id) === p) keep(d, p, json) }
        return JSONObject(json)
    }

    fun plainText(json: String): String {
        val lines = JSONObject(json).getJSONArray("lines")
        return (0 until lines.length()).joinToString("\n") { i ->
            val l = lines.getJSONArray(i)
            (0 until l.length()).joinToString(" ") { l.getJSONObject(it).getString("t") }
        }
    }

    fun folders() = docs.map { it.folder }.filter { it.isNotEmpty() }.distinct().sortedBy { it.lowercase() }

    fun background(job: () -> Unit) = renders.execute(job)
    fun main(job: () -> Unit) = ui.post(job)
}
