package com.studylens.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class CaptureService : Service() {

    companion object {
        const val ACTION_STOP = "com.studylens.app.STOP"
        const val EXTRA_CODE = "result_code"
        const val EXTRA_DATA = "result_data"

        private const val CHANNEL_ID = "studylens"
        private const val NOTIF_ID = 7
        private const val HISTORY_LIMIT = 3000 // compact lines only: question start + answer
        private const val MAX_LONG_SIDE = 1568
        private const val ECO_LONG_SIDE = 1200
        private const val MANUAL_MAX_TOKENS = 2048
        private const val AUTO_MAX_TOKENS = 2048
        private const val MAX_PIXELS = 1_150_000
        private const val MAX_AUTO_ROUNDS = 40

        @Volatile
        var running = false
            private set
    }

    private class Shot(
        val base64: String,
        val width: Int,
        val height: Int,
        val scaleX: Float,
        val scaleY: Float,
        val offsetY: Int // rows cropped from the top (status bar)
    )

    private class Plan(val answers: String, val actions: List<JSONObject>, val next: String)

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager

    // Screen capture: ONE VirtualDisplay that stays open for the whole session (Android 14+ rule).
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private val imageLock = Any()
    private var latestImage: Image? = null

    @Volatile
    private var frameCount = 0L

    private var screenW = 0
    private var screenH = 0
    private var densityDpi = 0
    private var statusBarPx = 0
    private var navBarPx = 0

    // Overlays
    private var bubble: LinearLayout? = null
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var mainBtn: TextView
    private lateinit var autoBtn: TextView
    private lateinit var historyBtn: TextView
    private var panel: LinearLayout? = null
    private lateinit var panelText: TextView
    private lateinit var panelScroll: ScrollView
    private var stopPill: TextView? = null

    // State
    @Volatile
    private var busy = false

    @Volatile
    private var autoRunning = false

    @Volatile
    private var autoSession = 0
    private var autoThread: Thread? = null
    private val history = StringBuilder()
    private val autoLog = StringBuilder()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        // Restore the previous session's answers so they can be reopened without a new call.
        val saved = Prefs.loadHistory(this)
        if (saved.isNotEmpty()) synchronized(history) { history.append(saved) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY // already running

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data = projectionData(intent)
        if (code != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 14+: the foreground service must be running before getMediaProjection().
        startForegroundNow()
        try {
            readScreenSize()
            startProjection(code, data)
            createOverlays()
        } catch (e: Exception) {
            Toast.makeText(this, "שגיאה בהפעלה: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun projectionData(intent: Intent?): Intent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra<Intent>(EXTRA_DATA)
        }
    }

    private fun startForegroundNow() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "StudyLens", NotificationManager.IMPORTANCE_LOW)
        )
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP), flags
        )
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java), flags
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("StudyLens פעיל")
            .setContentText("לחץ על הכפתור הצף כדי לנתח את המסך")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notif), "עצור", stopIntent
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun readScreenSize() {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            screenW = b.width()
            screenH = b.height()
        } else {
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            screenW = dm.widthPixels
            screenH = dm.heightPixels
        }
        densityDpi = resources.displayMetrics.densityDpi
        statusBarPx = systemDimen("status_bar_height")
        navBarPx = systemDimen("navigation_bar_height")
    }

    @Suppress("DiscouragedApi")
    private fun systemDimen(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun startProjection(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
            ?: throw IllegalStateException("לא התקבלה הרשאת צילום מסך")
        projection = mp
        // Android 14+: the callback must be registered before createVirtualDisplay().
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { stopSelf() }
            }
        }, main)

        val thread = HandlerThread("StudyLensCapture")
        thread.start()
        captureThread = thread

        val reader = newReader()
        imageReader = reader

        virtualDisplay = mp.createVirtualDisplay(
            "StudyLens", screenW, screenH, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, null
        )
    }

    private fun newReader(): ImageReader {
        val thread = captureThread ?: throw IllegalStateException("capture thread missing")
        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 4)
        // Keep only the newest frame; it is converted to a Bitmap only when needed.
        reader.setOnImageAvailableListener({ r ->
            val img = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                null
            }
            if (img != null) {
                synchronized(imageLock) {
                    latestImage?.close()
                    latestImage = img
                }
                frameCount++
            }
        }, Handler(thread.looper))
        return reader
    }

    /**
     * Rotation or a window-size change makes the old capture surface the wrong shape,
     * which would throw off every tap coordinate. Rebuild the capture at the new size
     * and refit the overlays instead of silently mis-tapping.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        main.postDelayed({ resizeIfNeeded() }, 400)
    }

    private fun resizeIfNeeded() {
        if (projection == null || virtualDisplay == null) return
        val oldW = screenW
        val oldH = screenH
        readScreenSize()
        if (screenW == oldW && screenH == oldH) return
        // Auto mode relies on stable coordinates; stop it rather than act on a stale frame.
        if (autoRunning) stopAuto("המסך הסתובב – עצרתי. הפעל שוב מצב אוטומטי.")
        try {
            val reader = newReader()
            synchronized(imageLock) {
                latestImage?.close()
                latestImage = null
            }
            virtualDisplay?.resize(screenW, screenH, densityDpi)
            virtualDisplay?.surface = reader.surface
            try {
                imageReader?.setOnImageAvailableListener(null, null)
                imageReader?.close()
            } catch (e: Exception) {
            }
            imageReader = reader
        } catch (e: Exception) {
            Toast.makeText(this, "שגיאה אחרי סיבוב המסך – הפעל מחדש", Toast.LENGTH_LONG).show()
            return
        }
        refitOverlays()
    }

    private fun refitOverlays() {
        panel?.let {
            val lp = it.layoutParams as WindowManager.LayoutParams
            lp.height = screenH / 2
            try {
                wm.updateViewLayout(it, lp)
            } catch (e: Exception) {
            }
        }
        bubble?.let {
            bubbleParams.x = bubbleParams.x.coerceIn(0, max(0, screenW - it.width))
            bubbleParams.y = bubbleParams.y.coerceIn(0, max(0, screenH - it.height))
            try {
                wm.updateViewLayout(it, bubbleParams)
            } catch (e: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------- capture

    private fun grabFrame(): Bitmap? {
        return synchronized(imageLock) {
            val img = latestImage ?: return null
            val w = img.width
            val h = img.height
            val plane = img.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride != 4) return null
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            if (rowStride == w * 4) {
                buffer.rewind()
                bmp.copyPixelsFromBuffer(buffer)
            } else {
                val packed = ByteArray(w * h * 4)
                for (y in 0 until h) {
                    buffer.position(y * rowStride)
                    buffer.get(packed, y * w * 4, w * 4)
                }
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
            }
            bmp
        }
    }

    /** Call on a worker thread right after hiding the overlays. */
    private fun waitForFreshFrame(framesBefore: Long): Bitmap {
        Thread.sleep(350)
        var waited = 0
        while (frameCount <= framesBefore && waited < 700) {
            Thread.sleep(50)
            waited += 50
        }
        return grabFrame() ?: throw ApiException("לא התקבלה תמונה מהמסך – נסה שוב")
    }

    /**
     * Crops the status bar and navigation bar (never useful to the model), then scales.
     * Image tokens ≈ width × height / 750, so every pixel removed saves tokens.
     * The scale is computed from the full screen, so cropping never raises the resolution.
     */
    private fun encode(src: Bitmap): Shot {
        val w = src.width
        val h = src.height
        val top = statusBarPx.coerceIn(0, h / 10)
        val bottom = navBarPx.coerceIn(0, h / 10)
        val longSide = if (Prefs.eco(this)) ECO_LONG_SIDE else MAX_LONG_SIDE
        val byLong = longSide.toFloat() / max(w, h)
        val byPixels = sqrt(MAX_PIXELS.toDouble() / (w.toDouble() * h.toDouble())).toFloat()
        val scale = min(1f, min(byLong, byPixels))

        val ch = h - top - bottom
        val cropped = if (top > 0 || bottom > 0) Bitmap.createBitmap(src, 0, top, w, ch) else src
        val sw = max(1, (w * scale).roundToInt())
        val sh = max(1, (ch * scale).roundToInt())
        val scaled = if (sw != w || sh != ch) Bitmap.createScaledBitmap(cropped, sw, sh, true) else cropped
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        if (scaled !== cropped && scaled !== src) scaled.recycle()
        if (cropped !== src) cropped.recycle()
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return Shot(b64, sw, sh, sw.toFloat() / w, sh.toFloat() / ch, top)
    }

    private fun fingerprint(src: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(src, 24, 48, true)
        val px = IntArray(24 * 48)
        small.getPixels(px, 0, 24, 0, 0, 24, 48)
        small.recycle()
        return IntArray(px.size) { i ->
            val c = px[i]
            (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)) / 3
        }
    }

    private fun sameScreen(a: IntArray, b: IntArray): Boolean {
        var diff = 0L
        for (i in a.indices) diff += abs(a[i] - b[i])
        return diff / a.size < 3
    }

    // ---------------------------------------------------------------- overlays

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun overlayParams(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT
    )

    private fun roundButton(label: String, sizeDp: Int, color: Int, textSp: Float): TextView {
        val b = TextView(this)
        b.text = label
        b.gravity = Gravity.CENTER
        b.textSize = textSp
        b.setTextColor(Color.WHITE)
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.OVAL
        bg.setColor(color)
        bg.setStroke(dp(2), Color.parseColor("#66FFFFFF"))
        b.background = bg
        b.elevation = dp(6).toFloat()
        b.layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        return b
    }

    private fun panelButton(label: String, onClick: () -> Unit): TextView {
        val b = TextView(this)
        b.text = label
        b.textSize = 14f
        b.setTextColor(Color.parseColor("#3F51B5"))
        b.setPadding(dp(12), dp(6), dp(12), dp(6))
        val bg = GradientDrawable()
        bg.cornerRadius = dp(14).toFloat()
        bg.setColor(Color.parseColor("#E8EAF6"))
        b.background = bg
        b.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(wrap, wrap)
        lp.marginStart = dp(6)
        b.layoutParams = lp
        return b
    }

    private fun createOverlays() {
        val notFocusable = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE

        // 1) Result panel – added first so the floating button always stays above it.
        val title = TextView(this)
        title.text = "StudyLens"
        title.textSize = 16f
        title.setTypeface(title.typeface, Typeface.BOLD)
        title.setTextColor(Color.parseColor("#1A237E"))

        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(14), dp(10), dp(14), dp(6))
        header.addView(title, LinearLayout.LayoutParams(0, wrap, 1f))
        header.addView(panelButton("העתק") { copyPanel() })
        header.addView(panelButton("איפוס") { resetHistory() })
        header.addView(panelButton("סגור") { hidePanel() })

        panelText = TextView(this)
        panelText.textSize = 15f
        panelText.setTextColor(Color.parseColor("#212121"))
        panelText.setLineSpacing(dp(3).toFloat(), 1f)
        panelText.textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        panelText.textAlignment = View.TEXT_ALIGNMENT_TEXT_START
        panelText.setPadding(dp(16), dp(4), dp(16), dp(28))

        panelScroll = ScrollView(this)
        panelScroll.addView(panelText, ViewGroup.LayoutParams(match, wrap))

        val p = LinearLayout(this)
        p.orientation = LinearLayout.VERTICAL
        p.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val r = dp(18).toFloat()
        val panelBg = GradientDrawable()
        panelBg.setColor(Color.parseColor("#F7FFFFFF"))
        panelBg.cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        panelBg.setStroke(dp(1), Color.parseColor("#22000000"))
        p.background = panelBg
        p.addView(header, LinearLayout.LayoutParams(match, wrap))
        p.addView(panelScroll, LinearLayout.LayoutParams(match, 0, 1f))
        p.visibility = View.GONE
        val pp = overlayParams(
            match, screenH / 2,
            notFocusable or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        )
        pp.gravity = Gravity.BOTTOM
        wm.addView(p, pp)
        panel = p

        // 2) Draggable floating buttons: 🔍 analyze, ⚡ auto mode, 📄 reopen saved answers.
        mainBtn = roundButton("🔍", 60, Color.parseColor("#3F51B5"), 24f)
        autoBtn = roundButton("⚡", 46, Color.parseColor("#FF8F00"), 19f)
        historyBtn = roundButton("📄", 46, Color.parseColor("#455A64"), 19f)
        val b = LinearLayout(this)
        b.orientation = LinearLayout.VERTICAL
        b.gravity = Gravity.CENTER_HORIZONTAL
        b.setPadding(dp(4), dp(4), dp(4), dp(8))
        b.addView(mainBtn)
        val autoLp = LinearLayout.LayoutParams(dp(46), dp(46))
        autoLp.topMargin = dp(10)
        b.addView(autoBtn, autoLp)
        val histLp = LinearLayout.LayoutParams(dp(46), dp(46))
        histLp.topMargin = dp(10)
        b.addView(historyBtn, histLp)
        bubbleParams = overlayParams(wrap, wrap, notFocusable)
        bubbleParams.gravity = Gravity.TOP or Gravity.LEFT
        bubbleParams.x = max(0, screenW - dp(84))
        bubbleParams.y = screenH / 4
        mainBtn.setOnTouchListener(DragTouch { onMainClick() })
        autoBtn.setOnTouchListener(DragTouch { onAutoClick() })
        historyBtn.setOnTouchListener(DragTouch { onHistoryClick() })
        wm.addView(b, bubbleParams)
        bubble = b

        // 3) Auto-mode stop button (top of screen, only while auto mode runs).
        val s = TextView(this)
        s.text = "⏹ עצור מצב אוטומטי"
        s.textSize = 15f
        s.setTextColor(Color.WHITE)
        s.setTypeface(s.typeface, Typeface.BOLD)
        s.setPadding(dp(18), dp(10), dp(18), dp(10))
        val sBg = GradientDrawable()
        sBg.cornerRadius = dp(24).toFloat()
        sBg.setColor(Color.parseColor("#E53935"))
        s.background = sBg
        s.elevation = dp(8).toFloat()
        s.visibility = View.GONE
        s.setOnClickListener { stopAuto("נעצר – השליטה חזרה אליך.") }
        val sp = overlayParams(wrap, wrap, notFocusable)
        sp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        sp.y = dp(6)
        wm.addView(s, sp)
        stopPill = s
    }

    private inner class DragTouch(private val onClick: () -> Unit) : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var downX = 0f
        private var downY = 0f
        private var moved = false
        private val slop = ViewConfiguration.get(this@CaptureService).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val root = bubble ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = bubbleParams.x
                    startY = bubbleParams.y
                    downX = event.rawX
                    downY = event.rawY
                    moved = false
                    v.alpha = 0.75f
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).roundToInt()
                    val dy = (event.rawY - downY).roundToInt()
                    if (!moved && abs(dx) + abs(dy) > slop) moved = true
                    if (moved) {
                        bubbleParams.x = (startX + dx).coerceIn(0, max(0, screenW - root.width))
                        bubbleParams.y = (startY + dy).coerceIn(0, max(0, screenH - root.height))
                        try {
                            wm.updateViewLayout(root, bubbleParams)
                        } catch (e: Exception) {
                            // view already removed
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    v.alpha = 1f
                    if (!moved) {
                        v.performClick()
                        onClick()
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1f
                }
            }
            return true
        }
    }

    private fun showPanel(text: String) {
        if (!running) return
        panelText.text = text
        panel?.visibility = View.VISIBLE
        panelScroll.post { panelScroll.scrollTo(0, 0) }
    }

    private fun hidePanel() {
        panel?.visibility = View.GONE
    }

    private fun setBusy(isBusy: Boolean) {
        mainBtn.text = if (isBusy) "⏳" else "🔍"
    }

    private fun copyPanel() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("StudyLens", panelText.text))
        Toast.makeText(this, "הועתק", Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- history

    private fun historySnapshot(): String = synchronized(history) { history.toString() }

    /**
     * Stores only "question start → answer" per question (no explanations, no notes).
     * That is all the model needs to skip questions it already answered.
     */
    private fun appendHistory(text: String) {
        val clean = compactAnswers(text)
        if (clean.isEmpty()) return
        synchronized(history) {
            if (history.isNotEmpty()) history.append("\n")
            history.append(clean)
            if (history.length > HISTORY_LIMIT) {
                history.delete(0, history.length - HISTORY_LIMIT)
                val nl = history.indexOf("\n")
                if (nl >= 0) history.delete(0, nl + 1) // don't keep a half line
            }
            Prefs.saveHistory(this, history.toString())
        }
    }

    private fun compactAnswers(text: String): String {
        val out = ArrayList<String>()
        var pendingQuestion: String? = null
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val lower = line.lowercase()
            if (line.startsWith("שאלה") || lower.startsWith("question")) {
                pendingQuestion?.let { out.add(it) }
                pendingQuestion = line
            } else if (line.startsWith("תשובה") || lower.startsWith("answer")) {
                val answer = line.substringAfter(':').trim()
                val q = pendingQuestion
                out.add(if (q != null) "$q → $answer" else answer)
                pendingQuestion = null
            }
            // explanations, "scroll down" hints and other notes are dropped
        }
        pendingQuestion?.let { out.add(it) }
        return out.joinToString("\n")
    }

    private fun resetHistory() {
        synchronized(history) { history.setLength(0) }
        Prefs.clearSaved(this)
        showPanel("ההיסטוריה והתשובות השמורות נוקו. הפעולה הבאה מתחילה מההתחלה.")
    }

    /** Reopens the last saved answers with no API call (free). */
    private fun onHistoryClick() {
        if (busy) return
        val saved = Prefs.lastResult(this).ifBlank { synchronized(history) { history.toString() } }
        if (saved.isBlank()) {
            showPanel("אין עדיין תשובות שמורות. לחץ 🔍 כדי לקבל תשובות.")
        } else {
            showPanel(saved)
        }
    }

    // ---------------------------------------------------------------- manual mode

    private fun onMainClick() {
        if (busy || autoRunning) return
        val key = Prefs.apiKey(this)
        if (key.isEmpty()) {
            showPanel("חסר Claude API key. פתח את StudyLens והכנס מפתח.")
            return
        }
        val model = Prefs.model(this)
        busy = true
        setBusy(true)
        val framesBefore = frameCount
        bubble?.visibility = View.GONE
        hidePanel()

        Thread {
            val result = try {
                val frame = waitForFreshFrame(framesBefore)
                val shot = encode(frame)
                frame.recycle()
                main.post {
                    bubble?.visibility = View.VISIBLE
                    showPanel("מנתח את המסך…")
                }
                val text = ClaudeClient.send(
                    key, model, Prompts.MANUAL_SYSTEM,
                    Prompts.manualUser(historySnapshot()), shot.base64, MANUAL_MAX_TOKENS
                )
                appendHistory(text)
                text
            } catch (e: Exception) {
                "שגיאה: ${e.message ?: e.javaClass.simpleName}"
            }
            if (!result.startsWith("שגיאה")) Prefs.saveResult(this, result)
            main.post {
                busy = false
                if (running) {
                    setBusy(false)
                    bubble?.visibility = View.VISIBLE
                    showPanel(result)
                }
            }
        }.start()
    }

    // ---------------------------------------------------------------- auto mode

    private fun onAutoClick() {
        if (busy || autoRunning) return
        val key = Prefs.apiKey(this)
        if (key.isEmpty()) {
            showPanel("חסר Claude API key. פתח את StudyLens והכנס מפתח.")
            return
        }
        if (TapService.instance == null) {
            showPanel(
                "מצב אוטומטי צריך את שירות הנגישות של StudyLens.\n\n" +
                    "במסך שנפתח: בחר \"StudyLens – מצב אוטומטי\" והפעל.\n\n" +
                    "אם האפשרות אפורה (אנדרואיד 13 ומעלה): הגדרות ← אפליקציות ← StudyLens ← ⋮ למעלה ← " +
                    "\"אפשר הגדרות מוגבלות\", ואז חזור לכאן."
            )
            try {
                startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                // settings screen not available
            }
            return
        }
        val model = Prefs.model(this)
        autoSession++
        val session = autoSession
        autoRunning = true
        synchronized(autoLog) { autoLog.setLength(0) }
        hidePanel()
        bubble?.visibility = View.GONE
        stopPill?.text = "⏹ עצור מצב אוטומטי"
        stopPill?.visibility = View.VISIBLE
        val t = Thread { runAuto(session, key, model) }
        autoThread = t
        t.start()
    }

    /** Main thread. Stops auto mode immediately and gives control back to the user. */
    private fun stopAuto(message: String) {
        if (!autoRunning) return
        autoRunning = false
        autoSession++
        autoThread?.interrupt()
        finishAutoUi(message)
    }

    private fun finishAutoUi(message: String) {
        if (!running) return
        stopPill?.visibility = View.GONE
        bubble?.visibility = View.VISIBLE
        setBusy(false)
        val log = synchronized(autoLog) { autoLog.toString().trim() }
        val full = if (log.isEmpty()) message else "$message\n\n$log"
        if (log.isNotEmpty()) Prefs.saveResult(this, full)
        showPanel(full)
    }

    private fun runAuto(session: Int, key: String, model: String) {
        fun alive() = autoRunning && autoSession == session

        var endMessage = "המצב האוטומטי הסתיים."
        var prevPrint: IntArray? = null
        var prevNext = ""
        var stuck = 0
        var noChange = 0
        try {
            var round = 0
            while (alive()) {
                if (round >= MAX_AUTO_ROUNDS) {
                    endMessage = "עצרתי אחרי $MAX_AUTO_ROUNDS סבבים."
                    break
                }
                round++
                val r = round
                setPill(session, "⏹ עצור · סבב $r · מצלם")
                val frame = captureForAuto(session)
                val print = fingerprint(frame)
                val prev = prevPrint
                prevPrint = print
                val same = prev != null && sameScreen(prev, print)

                // The last scroll did nothing -> probably the end of the page.
                if (prevNext == "scroll" && same) {
                    frame.recycle()
                    stuck++
                    if (stuck >= 2) {
                        endMessage = "הגעתי לסוף הדף – אין עוד שאלות לגלול אליהן."
                        break
                    }
                    scroll()
                    Thread.sleep(1100)
                    continue
                }
                stuck = 0

                // The screen hasn't changed for several rounds -> the model is looping on the
                // same question (e.g. a dropdown it keeps reopening). Stop before burning credits.
                if (same) noChange++ else noChange = 0
                if (noChange >= 3) {
                    frame.recycle()
                    endMessage = "נתקעתי על אותה שאלה (כנראה תפריט נפתח או שאלת גרירה) — עצרתי כדי לא לבזבז קרדיטים. ענה עליה ידנית לפי התשובה למעלה."
                    break
                }

                val shot = encode(frame)
                frame.recycle()
                if (!alive()) break

                setPill(session, "⏹ עצור · סבב $r · חושב")
                val raw = ClaudeClient.send(
                    key, model, Prompts.AUTO_SYSTEM,
                    Prompts.autoUser(historySnapshot(), shot.width, shot.height), shot.base64,
                    AUTO_MAX_TOKENS
                )
                if (!alive()) break
                val plan = parsePlan(raw)
                if (plan.answers.isNotBlank()) {
                    appendHistory(plan.answers)
                    synchronized(autoLog) {
                        if (autoLog.isNotEmpty()) autoLog.append("\n\n")
                        autoLog.append(plan.answers.trim())
                    }
                }

                setPill(session, "⏹ עצור · סבב $r · מסמן")
                var next = plan.next
                var tapped = 0
                var typed = 0
                var dragged = 0
                var selected = 0
                // Run the WHOLE plan the model made for this screen, in order, instead of one
                // action per look. The keyboard is closed between actions so coordinates stay valid.
                for (action in plan.actions) {
                    if (!alive()) break
                    when (action.optString("type").lowercase()) {
                        "type" -> typed++
                        "tap" -> tapped++
                        "drag" -> dragged++
                        "select" -> selected++
                    }
                    perform(action, shot)
                    if (TapService.instance?.hideKeyboardIfShown() == true) Thread.sleep(500)
                    Thread.sleep(400)
                }
                synchronized(autoLog) {
                    if (autoLog.isNotEmpty()) autoLog.append("\n")
                    autoLog.append("· סבב $r: $tapped לחיצות, $typed הקלדות, $selected בחירות, $dragged גרירות, next=$next")
                }
                if (TapService.instance?.hideKeyboardIfShown() == true) Thread.sleep(500)
                if (!alive()) break

                when (next) {
                    "done" -> {
                        endMessage = "סיימתי – לא נמצאו עוד שאלות. בדוק את התשובות לפני ההגשה."
                        break
                    }

                    "stay" -> Thread.sleep(900)
                    else -> {
                        scroll()
                        Thread.sleep(1100)
                    }
                }
                prevNext = next
            }
        } catch (e: InterruptedException) {
            return // stopped by the user – UI already updated
        } catch (e: Exception) {
            endMessage = "המצב האוטומטי נעצר בגלל שגיאה:\n${e.message ?: e.javaClass.simpleName}"
        }
        main.post {
            if (autoRunning && autoSession == session) {
                autoRunning = false
                finishAutoUi(endMessage)
            }
        }
    }

    private fun setPill(session: Int, text: String) {
        main.post {
            if (autoRunning && autoSession == session) stopPill?.text = text
        }
    }

    private fun captureForAuto(session: Int): Bitmap {
        val before = onMain {
            val c = frameCount
            stopPill?.visibility = View.GONE
            c
        }
        try {
            return waitForFreshFrame(before)
        } finally {
            main.post {
                if (autoRunning && autoSession == session) stopPill?.visibility = View.VISIBLE
            }
        }
    }

    private fun scroll() {
        val svc = TapService.instance ?: throw ApiException("שירות הנגישות כבוי – הפעל אותו מחדש בהגדרות")
        svc.scrollDownBlocking(screenW, screenH)
    }

    /** Runs one model action. Returns true if the page layout may have moved (keyboard etc.). */
    private fun perform(a: JSONObject, shot: Shot): Boolean {
        val svc = TapService.instance ?: throw ApiException("שירות הנגישות כבוי – הפעל אותו מחדש בהגדרות")
        val type = a.optString("type").lowercase()
        if (type == "scroll") {
            svc.scrollDownBlocking(screenW, screenH)
            return true
        }
        val ix = a.optDouble("x", Double.NaN)
        val iy = a.optDouble("y", Double.NaN)
        if (ix.isNaN() || iy.isNaN()) return false
        if (ix < 0 || iy < 0 || ix > shot.width || iy > shot.height) return false
        val x = (ix / shot.scaleX).toFloat().coerceIn(1f, screenW - 1f)
        val y = (shot.offsetY + iy / shot.scaleY).toFloat().coerceIn(1f, screenH - 1f)

        if (type == "select") {
            // Open the dropdown at (x,y), then pick the option by its text — all in one round,
            // so there is no open-then-reopen loop.
            val text = a.optString("text")
            svc.smartTap(x.roundToInt(), y.roundToInt(), screenW)
            Thread.sleep(850) // let the dropdown popup window open and register
            svc.clickByText(text)
            return true
        }
        if (type == "drag") {
            val ix2 = a.optDouble("x2", Double.NaN)
            val iy2 = a.optDouble("y2", Double.NaN)
            if (ix2.isNaN() || iy2.isNaN()) return false
            val x2 = (ix2 / shot.scaleX).toFloat().coerceIn(1f, screenW - 1f)
            val y2 = (shot.offsetY + iy2 / shot.scaleY).toFloat().coerceIn(1f, screenH - 1f)
            svc.dragBlocking(x, y, x2, y2, screenW)
            return true
        }
        if (type == "tap") {
            svc.smartTap(x.roundToInt(), y.roundToInt(), screenW)
            return false
        }
        if (type == "type") {
            val text = a.optString("text")
            // Prefer setting the text directly on the field (no keyboard, no layout jump).
            val direct = svc.findEditableAt(x.roundToInt(), y.roundToInt(), screenW)
            if (direct != null && svc.setText(direct, text)) return false
            svc.smartTap(x.roundToInt(), y.roundToInt(), screenW)
            Thread.sleep(700)
            val node = svc.focusedEditable() ?: svc.findEditableAt(x.roundToInt(), y.roundToInt(), screenW)
            if (node != null) svc.setText(node, text)
            return true
        }
        return false
    }

    private fun parsePlan(raw: String): Plan {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw ApiException("המודל לא החזיר JSON:\n${raw.take(300)}")
        }
        val o = try {
            JSONObject(raw.substring(start, end + 1))
        } catch (e: Exception) {
            throw ApiException("JSON לא תקין מהמודל:\n${raw.take(300)}")
        }
        val actions = ArrayList<JSONObject>()
        val arr = o.optJSONArray("actions")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { actions.add(it) }
            }
        }
        val next = o.optString("next", "scroll").trim().lowercase()
        val safeNext = if (next == "scroll" || next == "stay" || next == "done") next else "scroll"
        return Plan(o.optString("answers", ""), actions, safeNext)
    }

    /** Runs [block] on the main thread and waits for its result (worker threads only). */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result: T? = null
        var error: Throwable? = null
        main.post {
            try {
                result = block()
            } catch (t: Throwable) {
                error = t
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(5, TimeUnit.SECONDS)) throw IllegalStateException("UI timeout")
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    // ---------------------------------------------------------------- teardown

    override fun onDestroy() {
        running = false
        autoRunning = false
        autoSession++
        autoThread?.interrupt()
        for (v in listOf<View?>(stopPill, bubble, panel)) {
            if (v != null) {
                try {
                    wm.removeView(v)
                } catch (e: Exception) {
                    // not attached
                }
            }
        }
        stopPill = null
        bubble = null
        panel = null
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
        }
        virtualDisplay = null
        synchronized(imageLock) {
            latestImage?.close()
            latestImage = null
        }
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (e: Exception) {
        }
        imageReader = null
        captureThread?.quitSafely()
        captureThread = null
        try {
            projection?.stop()
        } catch (e: Exception) {
        }
        projection = null
        super.onDestroy()
    }
}
