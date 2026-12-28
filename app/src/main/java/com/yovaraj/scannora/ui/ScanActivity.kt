package com.yovaraj.scannora.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.addCallback
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.yovaraj.scannora.R
import com.yovaraj.scannora.core.Native
import com.yovaraj.scannora.data.Doc
import com.yovaraj.scannora.data.Importer
import com.yovaraj.scannora.data.Page
import com.yovaraj.scannora.data.Prefs
import com.yovaraj.scannora.data.Side
import com.yovaraj.scannora.data.Store
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/** The camera. Put pages down one after another and each is scanned by itself. */
class ScanActivity : Screen() {
    private var doc: Doc? = null
    private val retake by lazy { intent.getStringExtra(PAGE) }
    private val retakeSide by lazy { intent.getIntExtra(SIDE, -1) }
    private val fromPages by lazy { intent.getBooleanExtra(RETURN, false) }

    private lateinit var preview: PreviewView
    private lateinit var finder: Finder
    private lateinit var hint: TextView
    private lateinit var shutter: View
    private lateinit var done: TextView
    private lateinit var last: ImageView
    private lateinit var light: SeekBar
    private lateinit var lightRow: LinearLayout
    private lateinit var modes: LinearLayout
    private lateinit var flash: ImageView
    private lateinit var denied: LinearLayout
    private lateinit var white: View

    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var session = 0L
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private val sound by lazy { MediaActionSound() }
    private lateinit var level: Level

    @Volatile private var isLevel = true
    @Volatile private var closed = false
    private var quad: FloatArray? = null
    private var busy = false
    private var savedAt = 0L
    private var shots = 0

    /** Scanning ID cards: two shots, front and back, make one page. */
    @Volatile private var cards = false
    /** A card whose back is still to come. */
    private var halfCard: Page? = null

    private enum class Focus { NONE, RUNNING, LOCKED, FAILED }
    private var focus = Focus.NONE
    private var focusRun = 0
    private var tapped = false

    private var autoLight = true
    private var lightAt = 0L

    private val observer = { refresh() }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) start() else denied.visibility = View.VISIBLE
    }
    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            toast(R.string.importing)
            Importer.add(this, need(), uris, cards) { ok, bad ->
                if (bad > 0) toast(resources.getQuantityString(R.plurals.import_failed, bad, bad), true)
                if (ok > 0 && !isFinishing) open()
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        doc = Store.doc(state?.getString(DOC) ?: intent.getStringExtra(DOC))
        cards = state?.getBoolean(CARDS) ?: (retakeSide >= 0)
        halfCard = doc?.page(state?.getString(HALF))
        level = Level(this) { x, y, degrees -> tilted(x, y, degrees) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        build()
        onBackPressedDispatcher.addCallback(this) { if (doc?.pages.isNullOrEmpty() || retake != null) finish() else open() }
        Store.observe(observer)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start()
        else if (state == null) askCamera.launch(Manifest.permission.CAMERA)
        else denied.visibility = View.VISIBLE
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        doc?.let { out.putString(DOC, it.id) }
        out.putBoolean(CARDS, cards)
        halfCard?.let { out.putString(HALF, it.id) }
    }

    override fun onStart() {
        super.onStart()
        Store.paused = true
        if (Prefs.level) level.start()
        if (camera == null && denied.visibility == View.VISIBLE &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) start()
        refresh()
    }

    override fun onStop() {
        super.onStop()
        level.stop()
        Store.paused = false
    }

    override fun onDestroy() {
        super.onDestroy()
        closed = true
        Store.unobserve(observer)
        ui.removeCallbacksAndMessages(null)
        val s = session
        session = 0
        worker.execute { if (s != 0L) Native.freeSession(s) }
        worker.shutdown()
    }

    // ---- Layout ----

    @SuppressLint("ClickableViewAccessibility")
    private fun build() {
        val w = Color.WHITE
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        finder = Finder(this).apply { grid = Prefs.grid; card = cards }
        white = View(this).apply { setBackgroundColor(w); alpha = 0f }
        hint = label(getString(R.string.hint_place), 15f, w, true).apply {
            background = round(0xB3082653.toInt(), 20)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val box = CameraBox(this).apply {
            addView(preview, fr(MATCH, MATCH))
            addView(finder, fr(MATCH, MATCH))
            addView(white, fr(MATCH, MATCH))
            addView(hint, fr(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL) { setMargins(dp(12), 0, dp(12), dp(16)) })
        }
        finder.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                tapped = true
                focusAt(e.x, e.y)
            }
            true
        }

        flash = iconButton(FLASH_ICONS[Prefs.flash], FLASH_NAMES[Prefs.flash], w) { nextFlash() }
        val mode = chip(getString(if (Prefs.auto) R.string.auto else R.string.manual), Prefs.auto) {}
        mode.setOnClickListener {
            Prefs.auto = !Prefs.auto
            mode.setText(if (Prefs.auto) R.string.auto else R.string.manual)
            mode.background = pressable(if (Prefs.auto) 0xFF0669DB.toInt() else 0xFF33415C.toInt(), 20)
            if (session != 0L) Native.resetSession(session)
        }
        mode.setTextColor(w)
        if (!Prefs.auto) mode.background = pressable(0xFF33415C.toInt(), 20)
        val grid = iconButton(R.drawable.ic_grid, R.string.grid, w) {}
        val bubble = iconButton(R.drawable.ic_level, R.string.level, w) {}
        fun mark() {
            grid.alpha = if (Prefs.grid) 1f else 0.5f
            grid.isSelected = Prefs.grid
            bubble.alpha = if (Prefs.level) 1f else 0.5f
            bubble.isSelected = Prefs.level
        }
        mark()
        grid.setOnClickListener { Prefs.grid = !Prefs.grid; finder.grid = Prefs.grid; mark() }
        bubble.setOnClickListener {
            if (!level.available) return@setOnClickListener toast(R.string.no_level)
            Prefs.level = !Prefs.level
            if (Prefs.level) level.start() else { level.stop(); isLevel = true; finder.hideLevel() }
            mark()
        }
        val sun = iconButton(R.drawable.ic_sun, R.string.light, w) {
            lightRow.visibility = if (lightRow.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
            modes.visibility = if (lightRow.visibility == View.VISIBLE || retake != null) View.INVISIBLE else View.VISIBLE
        }
        val top = row {
            setPadding(dp(4), dp(4), dp(8), dp(4))
            addView(iconButton(R.drawable.ic_close, R.string.close, w) { onBackPressedDispatcher.onBackPressed() })
            addView(View(context), lin(0, 1, 1f))
            addView(flash)
            addView(sun)
            addView(grid)
            addView(bubble)
            addView(mode, lin(WRAP, dp(40)) { marginStart = dp(8) })
        }

        light = SeekBar(this).apply {
            contentDescription = getString(R.string.light)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                    if (!user) return
                    autoLight = false
                    camera?.let { it.cameraControl.setExposureCompensationIndex(p + it.cameraInfo.exposureState.exposureCompensationRange.lower) }
                }
                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = Unit
            })
        }
        lightRow = row {
            setPadding(dp(16), 0, dp(16), 0)
            visibility = View.INVISIBLE
            addView(icon(R.drawable.ic_sun, w), lin(dp(20), dp(20)))
            addView(light, lin(0, dp(48), 1f))
            addView(label(getString(R.string.auto_light), 14f, w, true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { autoLight = true; toast(R.string.auto_light_on) }
            })
        }

        modes = row { visibility = if (retake != null) View.INVISIBLE else View.VISIBLE }
        paintModes()

        shutter = FrameLayout(this).apply {
            background = pressable(Color.TRANSPARENT, 40, w)
            contentDescription = getString(R.string.take)
            addView(View(context).apply { background = round(w, 32) }, fr(dp(62), dp(62), Gravity.CENTER))
            setOnClickListener { shoot() }
        }
        last = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = pressable(0xFF33415C.toInt(), 10)
            clipToOutline = true
            contentDescription = getString(R.string.import_files)
            setOnClickListener { if (doc?.pages.isNullOrEmpty()) pick.launch(IMPORT_TYPES) else open() }
        }
        done = label(getString(R.string.done), 15f, w, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(18), 0, dp(18), 0)
            background = pressable(0xFF0669DB.toInt(), 24)
            setOnClickListener { open() }
        }
        val importer = iconButton(R.drawable.ic_import, R.string.import_files, w) { pick.launch(IMPORT_TYPES) }
        val bottom = FrameLayout(this).apply {
            setPadding(dp(20), dp(4), dp(20), dp(16))
            if (retake == null) addView(row {
                addView(last, lin(dp(48), dp(60)))
                addView(importer, lin(dp(48), dp(48)) { marginStart = dp(8) })
            }, fr(WRAP, WRAP, Gravity.CENTER_VERTICAL or Gravity.START))
            addView(shutter, fr(dp(76), dp(76), Gravity.CENTER))
            addView(done, fr(WRAP, WRAP, Gravity.CENTER_VERTICAL or Gravity.END))
        }

        denied = column {
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            setBackgroundColor(0xFF082653.toInt())
            visibility = View.GONE
            isClickable = true
            addView(label(getString(R.string.camera_needed), 17f, w).apply { gravity = Gravity.CENTER })
            addView(button(R.string.open_settings) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }, lin(WRAP, WRAP) { topMargin = dp(20) })
            addView(button(R.string.import_files, false) { pick.launch(IMPORT_TYPES) }, lin(WRAP, WRAP) { topMargin = dp(12) })
        }

        show(FrameLayout(this).apply {
            setBackgroundColor(0xFF060D1A.toInt())
            addView(column {
                addView(top, lin(MATCH, WRAP))
                addView(FrameLayout(context).apply { addView(box, fr(WRAP, WRAP, Gravity.CENTER)) }, lin(MATCH, 0, 1f))
                addView(FrameLayout(context).apply {
                    addView(modes, fr(WRAP, dp(48), Gravity.CENTER))
                    addView(lightRow, fr(MATCH, WRAP))
                }, lin(MATCH, WRAP))
                addView(bottom, lin(MATCH, WRAP))
            }, fr(MATCH, MATCH))
            addView(denied, fr(MATCH, MATCH))
        })
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun paintModes() {
        modes.removeAllViews()
        for ((on, name) in listOf(false to R.string.mode_pages, true to R.string.mode_card)) {
            modes.addView(chip(getString(name), cards == on) { if (cards != on) switchTo(on) }.apply {
                background = pressable(if (cards == on) 0xFF0669DB.toInt() else 0xFF1B2942.toInt(), 20)
                setTextColor(Color.WHITE)
            }, lin(WRAP, dp(40)) { setMargins(dp(5), 0, dp(5), 0) })
        }
    }

    private fun switchTo(card: Boolean) {
        cards = card
        halfCard = null
        finder.card = card
        paintModes()
        zoom()
        freeFocus()
        if (session != 0L) Native.resetSession(session)
    }

    /** A card is small. Zooming in lets the phone stay far enough away to focus. */
    private fun zoom() {
        val cam = camera ?: return
        val most = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f
        cam.cameraControl.setZoomRatio(if (cards) minOf(2f, most) else 1f)
    }

    /** Which side of a card the next shot is: 0 front, 1 back. */
    private fun side() = if (retakeSide >= 0) retakeSide else if (halfCard != null) 1 else 0

    private fun refresh() {
        val d = doc
        val n = d?.pages?.size ?: 0
        done.visibility = if (n > 0 && retake == null) View.VISIBLE else View.GONE
        done.text = if (n > 0) getString(R.string.done_n, n) else getString(R.string.done)
        last.visibility = if (n > 0) View.VISIBLE else View.GONE
        if (d != null && n > 0) {
            last.contentDescription = resources.getQuantityString(R.plurals.pages, n, n)
            Store.shown(d, d.pages.last())?.let { Thumbs.load(last, it, dp(60)) }
        }
    }

    // ---- Camera ----

    private fun start() {
        denied.visibility = View.GONE
        if (session == 0L) session = Native.newSession()
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (closed) return@addListener
            try {
                bind(future.get())
            } catch (e: Exception) {
                Log.e(TAG, "Camera failed", e)
                say(getString(R.string.camera_failed))
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bind(provider: ProcessCameraProvider) {
        val ratio = AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)
        val view = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build()).build()
        view.surfaceProvider = preview.surfaceProvider
        val still = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(97)
            .setResolutionSelector(
                ResolutionSelector.Builder().setAspectRatioStrategy(ratio)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    // 300 dpi on A4 needs 9 megapixels. Past 26 a photo only costs memory and time.
                    .setResolutionFilter { sizes, _ ->
                        sizes.filter { it.width.toLong() * it.height <= 26_000_000 }.ifEmpty { sizes }
                    }.build()
            ).build()
        val frames = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector.Builder().setAspectRatioStrategy(ratio)
                    .setResolutionStrategy(ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
            ).build()
        frames.setAnalyzer(worker, ::analyse)
        val back = CameraSelector.DEFAULT_BACK_CAMERA
        val selector = if (provider.hasCamera(back)) back else CameraSelector.DEFAULT_FRONT_CAMERA
        provider.unbindAll()
        val cam = provider.bindToLifecycle(this, selector, view, still, frames)
        camera = cam
        capture = still
        val ev = cam.cameraInfo.exposureState
        light.isEnabled = ev.isExposureCompensationSupported
        light.max = ev.exposureCompensationRange.let { it.upper - it.lower }
        light.progress = -ev.exposureCompensationRange.lower
        flash.visibility = if (cam.cameraInfo.hasFlashUnit()) View.VISIBLE else View.GONE
        applyFlash()
        zoom()
    }

    /** Runs on [worker]. */
    private fun analyse(f: ImageProxy) {
        f.use {
            val s = session
            if (closed || s == 0L) return
            val r = try {
                val (y, u, v) = f.planes
                Native.analyse(
                    s, y.buffer, u.buffer, v.buffer, y.rowStride, u.rowStride, u.pixelStride,
                    f.width, f.height, f.imageInfo.rotationDegrees, isLevel, Prefs.auto, cards, SystemClock.elapsedRealtime(),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Frame skipped", e)
                return
            }
            ui.post { if (!closed) frame(r) }
        }
    }

    private fun frame(r: FloatArray) {
        val state = r[0].toInt()
        quad = if (r[2] > 0f) r.copyOfRange(3, 11) else null
        finder.page(quad, r[1], state == Native.NEXT_PAGE)
        if (busy) return

        val waiting = state == Native.SEARCHING || state == Native.NEXT_PAGE
        if (waiting && !tapped && focus != Focus.NONE) freeFocus()
        // Focus and light are locked on the page itself while it settles, so the shot is instant.
        if (state != Native.NEXT_PAGE && focus == Focus.NONE && quad != null && r[1] > 0.15f) focusOnPage()

        val dark = adjustLight(r[11], r[12], quad != null)
        val place = if (!cards) R.string.hint_place else if (side() == 1) R.string.hint_back else R.string.hint_front
        val fresh = SystemClock.elapsedRealtime() - savedAt < 1500
        say(
            getString(
                when {
                    fresh -> R.string.hint_saved
                    state == Native.NEXT_PAGE -> if (!cards) R.string.hint_next else if (side() == 1) R.string.hint_back else R.string.hint_next_card
                    dark -> R.string.hint_dark
                    quad != null && r[12] > 0.45f && !autoLight -> R.string.hint_bright
                    !Prefs.auto -> if (quad != null) R.string.hint_manual else place
                    state == Native.LEVEL -> R.string.hint_level
                    state == Native.SETTLING || state == Native.CAPTURE -> R.string.hint_still
                    else -> place
                }
            )
        )
        if (state == Native.CAPTURE) shoot()
    }

    private fun say(s: String) {
        if (hint.text.toString() != s) hint.text = s
    }

    /**
     * Nudge exposure until paper reads as bright but not blown out. A plain light meter turns white
     * paper grey. Returns true when there simply isn't enough light.
     */
    private fun adjustLight(paper: Float, glare: Float, onPage: Boolean): Boolean {
        val cam = camera ?: return false
        val ev = cam.cameraInfo.exposureState
        if (!ev.isExposureCompensationSupported) return onPage && paper < 80f
        val index = ev.exposureCompensationIndex
        val step = ev.exposureCompensationStep.toFloat().coerceAtLeast(0.05f)
        val limit = (1.7f / step).toInt()
        val now = SystemClock.elapsedRealtime()
        if (autoLight && onPage && now - lightAt > 450) {
            lightAt = now
            // Work in half stops, so phones with very fine steps still react quickly.
            val jump = (0.34f / step).toInt().coerceAtLeast(1)
            val range = ev.exposureCompensationRange
            val next = when {
                glare > 0.12f || paper > 244f -> index - jump
                paper < 178f -> index + jump
                else -> index
            }.coerceIn(maxOf(range.lower, -limit), minOf(range.upper, limit))
            if (next != index) {
                cam.cameraControl.setExposureCompensationIndex(next)
                light.progress = next - range.lower
            }
        }
        return onPage && paper < 90f && index >= minOf(ev.exposureCompensationRange.upper, limit) - 1
    }

    // ---- Focus ----

    private fun focusOnPage() {
        val q = quad
        val x = if (q == null) 0.5f else (q[0] + q[2] + q[4] + q[6]) / 4f
        val y = if (q == null) 0.5f else (q[1] + q[3] + q[5] + q[7]) / 4f
        focusAt(x * finder.width, y * finder.height)
    }

    /** Focus, meter and hold both until the next page. */
    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val point = preview.meteringPointFactory.createPoint(x, y)
        val all = FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        val run = ++focusRun
        focus = Focus.RUNNING
        finder.focus(x, y, 1)
        val job = cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point, all).disableAutoCancel().build())
        job.addListener({
            if (run != focusRun || closed) return@addListener
            val ok = try { job.get().isFocusSuccessful } catch (e: Exception) { false }
            focus = if (ok) Focus.LOCKED else Focus.FAILED
            finder.focus(x, y, if (ok) 2 else 3)
            // A failed lock is worse than none: go back to continuous focus and shoot with that.
            if (!ok) cam.cameraControl.cancelFocusAndMetering()
            ui.postDelayed({ if (run == focusRun) finder.focus(x, y, 0) }, 900)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun freeFocus() {
        focusRun++
        focus = Focus.NONE
        tapped = false
        finder.focus(0f, 0f, 0)
        camera?.cameraControl?.cancelFocusAndMetering()
    }

    // ---- Taking the picture ----

    private fun shoot() {
        if (busy || capture == null) return
        busy = true
        if (focus == Focus.NONE) focusOnPage()
        whenFocused(SystemClock.elapsedRealtime() + 1600)
    }

    private fun whenFocused(limit: Long) {
        if (closed) return
        if (focus == Focus.RUNNING && SystemClock.elapsedRealtime() < limit) {
            ui.postDelayed({ whenFocused(limit) }, 30)
        } else {
            take()
        }
    }

    private fun take() {
        val cap = capture ?: return
        val d = need()
        val page = Page(quad = quad, filter = Prefs.filter, located = false)
        val file = Store.source(d, page)
        file.parentFile?.mkdirs()
        // Remember this sheet now, before anyone lifts it away.
        Native.captured(session)
        // Some cameras drop a picture without a word. Give up after a while and scan the page again.
        val shot = ++shots
        ui.postDelayed({ if (shot == shots && busy) missed(file) }, 15_000)
        cap.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onCaptureStarted() {
                    if (Prefs.sound) sound.play(MediaActionSound.SHUTTER_CLICK)
                    shutter.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    white.alpha = 0.7f
                    white.animate().alpha(0f).setDuration(220).start()
                }

                override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                    if (shot != shots) return drop(file)
                    shots++
                    busy = false
                    savedAt = SystemClock.elapsedRealtime()
                    if (closed && retake != null) return
                    freeFocusIfOpen()
                    if (!replace(d, page) && !keepSide(d, page)) {
                        d.pages += page
                        Store.save(d)
                        Store.process(d, page)
                    }
                }

                override fun onError(e: ImageCaptureException) {
                    Log.e(TAG, "Capture failed", e)
                    if (shot == shots) missed(file) else drop(file)
                }
            },
        )
    }

    private fun drop(f: File) { f.delete() }

    private fun missed(f: File) {
        shots++
        busy = false
        drop(f)
        if (closed) return
        freeFocus()
        if (session != 0L) Native.resetSession(session)
        toast(R.string.capture_failed)
    }

    private fun freeFocusIfOpen() {
        if (!closed) freeFocus()
    }

    /** In retake mode, put the new photo under the old page and go back. */
    private fun replace(d: Doc, shot: Page): Boolean {
        val old = d.page(retake) ?: return false
        if (retakeSide >= 0 && old.isCard) {
            putSide(d, old, retakeSide.coerceAtMost(old.sides.size), shot)
        } else {
            Store.source(d, shot).renameTo(Store.source(d, old))
            old.quad = shot.quad
            old.rotation = 0
        }
        old.located = false
        old.marks.clear()
        Store.edited(d, old, reread = true)
        setResult(Activity.RESULT_OK)
        finish()
        return true
    }

    private fun putSide(d: Doc, p: Page, i: Int, shot: Page) {
        val s = Side(shot.quad)
        if (i < p.sides.size) p.sides[i] = s else p.sides += s
        Store.source(d, shot).renameTo(Store.source(d, p, i))
    }

    /** In card mode the first shot starts a page and the second completes it. */
    private fun keepSide(d: Doc, shot: Page): Boolean {
        if (!cards) return false
        val half = halfCard?.takeIf { d.page(it.id) === it }
        if (half == null) {
            val p = Page(filter = Prefs.filter, located = false)
            putSide(d, p, 0, shot)
            d.pages += p
            halfCard = p
            Store.save(d)
            Store.process(d, p)
        } else {
            putSide(d, half, 1, shot)
            half.located = false
            halfCard = null
            Store.edited(d, half, reread = true)
        }
        return true
    }

    private fun need(): Doc = doc ?: Store.create(newTitle(this)).also { doc = it }

    private fun open() {
        val d = doc ?: return finish()
        if (!fromPages) startActivity(Intent(this, PagesActivity::class.java).putExtra(DOC, d.id))
        finish()
    }

    // ---- Flash and level ----

    private fun nextFlash() {
        Prefs.flash = (Prefs.flash + 1) % 4
        flash.setImageResource(FLASH_ICONS[Prefs.flash])
        flash.contentDescription = getString(FLASH_NAMES[Prefs.flash])
        toast(FLASH_NAMES[Prefs.flash])
        applyFlash()
    }

    private fun applyFlash() {
        val cam = camera ?: return
        capture?.flashMode = when (Prefs.flash) {
            1 -> ImageCapture.FLASH_MODE_AUTO
            2 -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        if (cam.cameraInfo.hasFlashUnit()) cam.cameraControl.enableTorch(Prefs.flash == 3)
    }

    private fun tilted(x: Float, y: Float, degrees: Float) {
        // Past 45 degrees the page is on a wall or a stand, where a flat level means nothing.
        if (degrees > 45f) {
            isLevel = true
            finder.hideLevel()
        } else {
            isLevel = degrees < 6f
            finder.level(x, y, degrees < 3f)
        }
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_CAMERA) {
            if (e.repeatCount == 0) shoot()
            return true
        }
        return super.onKeyDown(code, e)
    }

    companion object {
        private const val TAG = "Scannora"
        const val DOC = "doc"
        const val PAGE = "page"
        const val RETURN = "return"
        /** Which side of a card to take again: 0 front, 1 back. */
        const val SIDE = "side"
        private const val CARDS = "cards"
        private const val HALF = "half"
        val IMPORT_TYPES = arrayOf("image/*", "application/pdf")
        private val FLASH_ICONS = intArrayOf(R.drawable.ic_flash_off, R.drawable.ic_flash_auto, R.drawable.ic_flash_on, R.drawable.ic_torch)
        private val FLASH_NAMES = intArrayOf(R.string.flash_off, R.string.flash_auto, R.string.flash_on, R.string.flash_lamp)

        fun newTitle(c: Context): String =
            c.getString(R.string.new_title, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date()))
    }
}
