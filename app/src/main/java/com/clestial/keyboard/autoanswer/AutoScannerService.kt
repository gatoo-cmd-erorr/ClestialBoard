package com.clestial.keyboard.autoanswer

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.clestial.keyboard.Prefs
import com.clestial.keyboard.floating.ScreenOcrProcessor
import com.clestial.keyboard.math.AiRouterClient
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

class AutoScannerService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoScannerService? = null
            private set

        val isRunning: Boolean
            get() = instance != null

        var onStatusChangedListener: ((Boolean) -> Unit)? = null
        var onAnswerResultListener: ((AbcdSolutionResult) -> Unit)? = null
        var onStatusMessageListener: ((String) -> Unit)? = null
        var onProgressUpdateListener: ((Int, Int) -> Unit)? = null

        const val ACTION_AUTO_SOLVE_UPDATE = "com.clestial.keyboard.ACTION_AUTO_SOLVE_UPDATE"
        const val ACTION_DEBUG_START_AUTO_SOLVE = "com.clestial.keyboard.ACTION_DEBUG_START_AUTO_SOLVE"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_ANSWER_TEXT = "extra_answer_text"
        const val EXTRA_IS_RUNNING = "extra_is_running"

        private const val GEMINI_SCAN_URL = "https://celestial-api.lammaganteng.workers.dev/v1/gemini/scan"
        private const val MAX_SCROLL_STEPS = 4
        private const val SCROLL_SETTLE_DELAY_MS = 450L
        private const val RESTORE_SCROLL_DELAY_MS = 320L
        private const val AUTO_DEBOUNCE_MS = 1800L
        private const val PIN_BYPASS_COOLDOWN_MS = 2500L
    }

    private lateinit var prefs: Prefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private var immersiveOverlayView: View? = null

    var isPaused: Boolean = false
    private var lastQuestionText: String = ""

    private var lastQuestionStem: String = ""
    private var lastAnswerTimeMs: Long = 0L
    private var lastPinBypassMs: Long = 0L
    private var isScanningOrAnswering = false
    private var allowOwnPackageNodes = false
    private val debugTriggerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_DEBUG_START_AUTO_SOLVE) {
                Log.d("AutoScannerService", "Debug broadcast received -> startAutoSolveLoop()")
                startAutoSolveLoop()
            }
        }
    }
    private var pendingClickRunnable: Runnable? = null
    private var pendingLoopRunnable: Runnable? = null
    private val loopExecutor = Executors.newSingleThreadExecutor()
    private val loopHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    var isContinuousRunning: Boolean = false
        private set
    var isKkmMode: Boolean = false
        private set
    var answeredCount: Int = 0
        private set
    var totalQuestionsEstimate: Int = 30

    private data class ScannedNode(
        val node: AccessibilityNodeInfo,
        val text: String,
        val bounds: Rect,
        val visible: Boolean
    )

    private data class ScrollStepRecord(
        val usedNodeAction: Boolean
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = Prefs(this)
        val info = serviceInfo
        if (info != null) {
            info.flags = 0
            serviceInfo = info
        }
        if (prefs.hideNavigationEnabled) {
            setImmersiveMode(true)
        }
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                debugTriggerReceiver,
                IntentFilter(ACTION_DEBUG_START_AUTO_SOLVE),
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
        } catch (_: Exception) {
        }
        onStatusChangedListener?.invoke(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!::prefs.isInitialized) prefs = Prefs(this)
        if (event.packageName?.toString() == packageName) return

        val eventType = event.eventType
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val now = System.currentTimeMillis()
            if (now - lastPinBypassMs >= PIN_BYPASS_COOLDOWN_MS) {
                if (detectAndBypassPinning()) {
                    lastPinBypassMs = now
                    return
                }
            }
        }

        if (!prefs.autoAnswerEnabled) return
        if (isContinuousRunning) return

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            checkAndAutoAnswerDebounced()
        }
    }

    fun detectAndBypassPinning(preferNodeOnly: Boolean = false): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val lockState = am.lockTaskModeState
        if (lockState != ActivityManager.LOCK_TASK_MODE_PINNED &&
            lockState != ActivityManager.LOCK_TASK_MODE_LOCKED
        ) {
            return false
        }

        if (preferNodeOnly) {
            return tryClickUnpinNode()
        }
        return forceUnpinSystem()
    }

    fun forceUnpinSystem(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val lockState = am.lockTaskModeState
        if (lockState != ActivityManager.LOCK_TASK_MODE_PINNED &&
            lockState != ActivityManager.LOCK_TASK_MODE_LOCKED
        ) {
            return false
        }

        if (tryClickUnpinNode()) {
            emitStatus("Mode Semat terdeteksi: tombol keluar/unpin diklik otomatis.")
            return true
        }

        emitStatus("Mode Semat (Screen Pinning) terdeteksi, melepaskan sematan...")
        performGlobalAction(GLOBAL_ACTION_RECENTS)
        mainHandler.postDelayed({
            performGlobalAction(GLOBAL_ACTION_BACK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                dispatchVerticalSwipe(startYRatio = 0.99f, endYRatio = 0.50f) {
                    mainHandler.postDelayed({ tryClickUnpinNode() }, 180L)
                }
            } else {
                mainHandler.postDelayed({ tryClickUnpinNode() }, 180L)
            }
        }, 300L)
        return true
    }

    fun isScreenPinned(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val lockState = am.lockTaskModeState
        return lockState == ActivityManager.LOCK_TASK_MODE_PINNED ||
            lockState == ActivityManager.LOCK_TASK_MODE_LOCKED
    }

    fun simulateUnpinGesture(onFinished: (() -> Unit)? = null): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            onFinished?.invoke()
            return false
        }
        val dm = resources.displayMetrics
        val y = (dm.heightPixels * 0.95f).coerceIn(1f, dm.heightPixels - 1f)
        val backX = (dm.widthPixels * 0.20f).coerceIn(1f, dm.widthPixels - 1f)
        val recentsX = (dm.widthPixels * 0.80f).coerceIn(1f, dm.widthPixels - 1f)

        val pathBack = Path().apply { moveTo(backX, y) }
        val pathRecents = Path().apply { moveTo(recentsX, y) }

        val strokeBack = GestureDescription.StrokeDescription(pathBack, 0L, 2000L)
        val strokeRecents = GestureDescription.StrokeDescription(pathRecents, 0L, 2000L)

        val gesture = GestureDescription.Builder()
            .addStroke(strokeBack)
            .addStroke(strokeRecents)
            .build()

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onFinished?.invoke()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                onFinished?.invoke()
            }
        }, null)
        if (!dispatched) {
            onFinished?.invoke()
        }
        return dispatched
    }

    private fun tryClickUnpinNode(): Boolean {
        val roots = LinkedHashSet<AccessibilityNodeInfo>()
        try {
            windows?.forEach { w -> w.root?.let { roots.add(it) } }
        } catch (_: Exception) {
        }
        rootInActiveWindow?.let { roots.add(it) }

        val targetPhrases = listOf(
            "keluar dari mode semat",
            "keluar mode semat",
            "lepas sematan",
            "unpin",
            "oke",
            "mengerti"
        )
        for (root in roots) {
            val match = findNodeMatchingPhrases(root, targetPhrases, allowExactDialogOnly = true)
            if (match != null && performClickOnNodeOrParent(match)) {
                return true
            }
        }
        return false
    }

    private fun findNodeMatchingPhrases(
        node: AccessibilityNodeInfo?,
        phrases: List<String>,
        allowExactDialogOnly: Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val combined = "$text $desc".trim()

        if (combined.isNotEmpty()) {
            val isUnpinPhrase = combined.contains("keluar dari mode semat") ||
                combined.contains("keluar mode semat") ||
                combined.contains("lepas sematan") ||
                combined == "unpin" ||
                combined.contains("unpin")
            if (isUnpinPhrase) {
                return node
            }
            if (allowExactDialogOnly && (node.packageName?.toString() == "com.android.systemui")) {
                if (phrases.any { combined == it || combined.contains(it) }) {
                    return node
                }
            }
        }

        for (i in 0 until node.childCount) {
            val found = findNodeMatchingPhrases(node.getChild(i), phrases, allowExactDialogOnly)
            if (found != null) return found
        }
        return null
    }

    private fun performClickOnNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        var parent = node.parent
        while (parent != null) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            parent = parent.parent
        }
        return false
    }

    override fun onInterrupt() {
        stopGeneration()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        setImmersiveMode(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(debugTriggerReceiver)
        } catch (_: Exception) {
        }
        stopGeneration()
        setImmersiveMode(false)
        mainHandler.removeCallbacksAndMessages(null)
        loopHttpClient.dispatcher.cancelAll()
        loopExecutor.shutdownNow()
        if (instance === this) {
            instance = null
        }
        onStatusChangedListener?.invoke(false)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    fun setImmersiveMode(active: Boolean) {
        mainHandler.post {
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@post
            if (!active) {
                immersiveOverlayView?.let { v ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        v.windowInsetsController?.show(
                            WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
                        )
                    }
                    v.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
                    if (v.isAttachedToWindow) {
                        try {
                            wm.removeView(v)
                        } catch (_: Exception) {
                        }
                    }
                }
                immersiveOverlayView = null
                return@post
            }

            val view = immersiveOverlayView ?: View(this).also { immersiveOverlayView = it }
            view.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE

            if (!view.isAttachedToWindow) {
                val params = WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_FULLSCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                }
                try {
                    wm.addView(view, params)
                } catch (_: Exception) {
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                view.post {
                    view.windowInsetsController?.let { controller ->
                        controller.systemBarsBehavior =
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        controller.hide(
                            WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
                        )
                    }
                }
            }
        }
    }

    fun startAuto100() {
        isContinuousRunning = true
        isKkmMode = false
        triggerAutoAnswer { _, _ -> }
    }

    fun startAutoKkm() {
        isContinuousRunning = true
        isKkmMode = true
        triggerAutoAnswer { _, _ -> }
    }

    fun startAutoSolveLoop() {
        if (!::prefs.isInitialized) prefs = Prefs(this)
        isPaused = false
        isContinuousRunning = true
        isScanningOrAnswering = false
        pendingLoopRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLoopRunnable = null
        broadcastAutoSolveState(status = "Auto-Solving...", answerText = null, isRunning = true)
        runAutoSolveLoopStep()
    }

    fun stopAutoSolveLoop() {
        stopGeneration()
        broadcastAutoSolveState(status = "Dihentikan", answerText = null, isRunning = false)
    }

    fun stopGeneration() {
        isContinuousRunning = false
        isScanningOrAnswering = false
        pendingClickRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClickRunnable = null
        pendingLoopRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLoopRunnable = null
    }

    private fun broadcastAutoSolveState(status: String, answerText: String?, isRunning: Boolean) {
        mainHandler.post {
            val intent = Intent(ACTION_AUTO_SOLVE_UPDATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_STATUS, status)
                putExtra(EXTRA_IS_RUNNING, isRunning)
                if (answerText != null) {
                    putExtra(EXTRA_ANSWER_TEXT, answerText)
                }
            }
            sendBroadcast(intent)
        }
    }

    private fun runAutoSolveLoopStep() {
        if (!isContinuousRunning || isPaused) return
        val root = rootInActiveWindow
        if (root == null) {
            scheduleNextLoopStep(1500L)
            return
        }

        val nodes = collectNodesDeep(root)
        val screenText = nodes.joinToString("\n") { it.text }.trim()
        val (screenWidth, screenHeight) = getScreenDimensions()
        val hasLargeImage = hasLargeImageView(root, screenWidth, screenHeight)
        val forceVision = hasLargeImage || screenText.length < 20
        val currentStem = extractQuestionStem(screenText)
        Log.d("AutoScannerService", "LoopStep nodes=${nodes.size}, textLen=${screenText.length}, largeImg=$hasLargeImage, forceVision=$forceVision")

        // Pengaman Resume State: Abaikan teks statis pendek (<20) atau soal bergambar (wajib Vision)
        if (!forceVision &&
            currentStem.length >= 20 &&
            (currentStem == lastQuestionText || currentStem == lastQuestionStem)
        ) {
            Log.d("AutoScannerService", "Resume: Soal ini barusan dijawab ($currentStem). Langsung cari tombol Next.")
            mainHandler.postDelayed({ proceedToNextOrFinish() }, 400L)
            return
        }

        if (findButtonByKeywords(nodes, listOf("selesai", "finish")) != null &&
            findButtonByKeywords(nodes, listOf("berikutnya", "next", "lanjut")) == null &&
            screenText.length < 60
        ) {
            isContinuousRunning = false
            broadcastAutoSolveState("Selesai!", null, false)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val isLong = isLongQuestionDetected(root, nodes)
            if (isLong) {
                Log.d("AutoScannerService", "Soal panjang terdeteksi -> captureLongScreen()")
                captureLongScreen(root) { stitchedBmp ->
                    if (!isContinuousRunning || isPaused) {
                        if (stitchedBmp != null && !stitchedBmp.isRecycled) stitchedBmp.recycle()
                        return@captureLongScreen
                    }
                    if (stitchedBmp != null) {
                        solveLoopWithGeminiScan(stitchedBmp, screenText, isLongScreen = true)
                    } else {
                        solveLoopWithTextFallback(screenText)
                    }
                }
            } else {
                captureFullScreenBitmap { bmp ->
                    if (!isContinuousRunning || isPaused) {
                        if (bmp != null && !bmp.isRecycled) bmp.recycle()
                        return@captureFullScreenBitmap
                    }
                    if (bmp != null) {
                        solveLoopWithGeminiScan(bmp, screenText, isLongScreen = false)
                    } else {
                        solveLoopWithTextFallback(screenText)
                    }
                }
            }
        } else {
            if (isScreenPinned()) {
                mainHandler.post {
                    Toast.makeText(this, "Vision butuh Android 11+ di Pin Mode", Toast.LENGTH_SHORT).show()
                }
            }
            solveLoopWithTextFallback(screenText)
        }
    }

    private fun stopLoopWithError(statusMessage: String) {
        Log.e("AutoScannerService", "Auto-Solve dihentikan karena error: $statusMessage")
        stopGeneration()
        emitStatus(statusMessage)
        broadcastAutoSolveState(statusMessage, statusMessage, false)
    }

    private fun postToGeminiScanEndpoint(
        payload: String,
        currentStem: String,
        screenTextFallback: String,
        allowTextFallbackOnError: Boolean
    ) {
        val reqBuilder = Request.Builder()
            .url(GEMINI_SCAN_URL)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        val jwt = prefs.licenseJwtToken.trim()
        if (jwt.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $jwt")
        }

        loopHttpClient.newCall(reqBuilder.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e("AutoSolveLoop", "Scan Gemini gagal", e)
                mainHandler.post {
                    if (!isContinuousRunning || isPaused) return@post
                    if (allowTextFallbackOnError && screenTextFallback.length >= 5) {
                        solveLoopWithTextFallback(screenTextFallback)
                    } else {
                        stopLoopWithError("Gagal koneksi API Gemini: ${e.message ?: "Timeout"}")
                    }
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val body = response.use { it.body?.string().orEmpty() }
                val ok = response.isSuccessful
                mainHandler.post {
                    if (!isContinuousRunning || isPaused) return@post
                    if (!ok || body.isBlank()) {
                        if (allowTextFallbackOnError && screenTextFallback.length >= 5) {
                            solveLoopWithTextFallback(screenTextFallback)
                        } else {
                            val errMsg = try {
                                JSONObject(body).optString("error", "HTTP $code")
                            } catch (_: Exception) {
                                "HTTP $code"
                            }
                            stopLoopWithError("Error API Gemini ($errMsg)")
                        }
                        return@post
                    }
                    val extracted = try {
                        val t = body.trim()
                        if (t.startsWith("{")) JSONObject(t).optString("text", "").trim() else t
                    } catch (_: Exception) {
                        body.trim()
                    }
                    if (extracted.isBlank()) {
                        if (allowTextFallbackOnError && screenTextFallback.length >= 5) {
                            solveLoopWithTextFallback(screenTextFallback)
                        } else {
                            stopLoopWithError("Respons API Gemini kosong")
                        }
                    } else {
                        if (currentStem.length >= 20) {
                            lastQuestionText = currentStem
                            lastQuestionStem = currentStem
                        }
                        handleLoopAiReply(AiRouterClient.formatGeminiScanOutput(extracted))
                    }
                }
            }
        })
    }

    private fun solveLoopWithGeminiScan(
        bitmap: Bitmap,
        screenTextFallback: String,
        isLongScreen: Boolean = false
    ) {
        val currentStem = extractQuestionStem(screenTextFallback)
        loopExecutor.execute {
            val b64 = try {
                val maxSide = if (isLongScreen) 2560 else 1280
                ScreenOcrProcessor.bitmapToBase64Jpeg(bitmap, quality = 60, maxSide = maxSide)
            } catch (_: Exception) {
                ""
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }

            if (b64.isBlank()) {
                mainHandler.post { solveLoopWithTextFallback(screenTextFallback) }
                return@execute
            }

            val visionPrompt = if (isLongScreen) {
                AiRouterClient.LONG_SCREEN_VISION_SCAN_PROMPT
            } else {
                AiRouterClient.FULLSCREEN_VISION_SCAN_PROMPT
            }
            val payload = AiRouterClient.buildGeminiScanPayload(b64, visionPrompt)
            postToGeminiScanEndpoint(
                payload = payload,
                currentStem = currentStem,
                screenTextFallback = screenTextFallback,
                allowTextFallbackOnError = true
            )
        }
    }

    private fun solveLoopWithTextFallback(screenText: String) {
        if (!isContinuousRunning || isPaused) return
        if (screenText.length < 5) {
            stopLoopWithError("Teks soal tidak terbaca di layar")
            return
        }
        val currentStem = extractQuestionStem(screenText)
        val prompt = "Baca soal ujian ini dan jawab singkat.\nFormat wajib:\n[TIPE: PG|PG_KOMPLEKS|BENAR_SALAH|ISIAN]\n[KUNCI] <jawaban> | <alasan singkat>\n(Untuk PG_KOMPLEKS pisahkan koma misal A,B; untuk BENAR_SALAH misal 1:Benar, 2:Salah)\n---\n${screenText.take(1800)}"
        val payload = JSONObject().apply {
            put("text", screenText.take(1800))
            put("prompt", prompt)
        }.toString()

        postToGeminiScanEndpoint(
            payload = payload,
            currentStem = currentStem,
            screenTextFallback = "",
            allowTextFallbackOnError = false
        )
    }

    private fun handleLoopAiReply(formattedReply: String) {
        if (!isContinuousRunning) return
        Log.d("AutoScannerService", "AI Reply: $formattedReply")
        broadcastAutoSolveState("Auto-Solving...", formattedReply, true)

        val root = rootInActiveWindow
        if (root == null) {
            scheduleNextLoopStep(1500L)
            return
        }
        val nodes = collectNodesDeep(root)
        val parsed = AiRouterClient.parseAutoSolveReply(formattedReply)
        Log.d("AutoScannerService", "Parsed TIPE=${parsed.type}, letters=${parsed.letters}, tf=${parsed.trueFalseItems}")

        when (parsed.type) {
            AiRouterClient.ExamQuestionType.ISIAN -> {
                val editableNode = findEditableNode(root)
                if (editableNode != null) {
                    fillEditableNodeSafely(editableNode, parsed.essayText)
                    mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                } else {
                    abortLoopOnMissingAnswer("Jawaban tidak ditemukan di layar", formattedReply)
                }
            }

            AiRouterClient.ExamQuestionType.BENAR_SALAH -> {
                if (parsed.trueFalseItems.isEmpty()) {
                    abortLoopOnMissingAnswer("Jawaban tidak ditemukan di layar", formattedReply)
                } else {
                    executeTrueFalseRowClicks(root, nodes, parsed.trueFalseItems, 0, matchedCount = 0) { anyMatched ->
                        if (anyMatched) {
                            mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                        } else {
                            abortLoopOnMissingAnswer("Jawaban tidak ditemukan di layar", formattedReply)
                        }
                    }
                }
            }

            AiRouterClient.ExamQuestionType.PG_KOMPLEKS -> {
                val letters = parsed.letters
                if (letters.isNotEmpty()) {
                    clickCheckBoxesSequentially(nodes, root, letters, 0, matchedCount = 0) { allClicked ->
                        if (allClicked) {
                            mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                        } else {
                            abortLoopOnMissingAnswer("Jawaban tidak ditemukan di layar", formattedReply)
                        }
                    }
                } else {
                    abortLoopOnMissingAnswer("Jawaban tidak ditemukan di layar", formattedReply)
                }
            }

            AiRouterClient.ExamQuestionType.PG -> {
                val editableNode = findEditableNode(root)
                if (editableNode != null && !hasChoiceWidgets(root)) {
                    fillEditableNodeSafely(editableNode, parsed.essayText)
                    mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                    return
                }
                val singleLetter = parsed.letters.firstOrNull()
                val targetNode = findMatchingTargetNodeWithFallback(root, nodes, singleLetter, parsed.keyRaw)
                if (targetNode != null) {
                    clickChoiceNodeDirectOrGesture(targetNode) { clicked ->
                        if (clicked) {
                            mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                        } else {
                            abortLoopOnMissingAnswer("Jawaban tidak ditemukan di layar", formattedReply)
                        }
                    }
                } else {
                    abortLoopOnMissingAnswer("Jawaban tidak ditemukan di layar", formattedReply)
                }
            }
        }
    }

    private fun abortLoopOnMissingAnswer(reason: String, formattedReply: String) {
        Log.w("AutoScannerService", "Loop dijeda: $reason")
        lastQuestionText = ""
        lastQuestionStem = ""
        stopGeneration()
        emitStatus(reason)
        broadcastAutoSolveState(reason, formattedReply, false)
    }

    private fun clickCheckBoxesSequentially(
        nodes: List<ScannedNode>,
        root: AccessibilityNodeInfo,
        letters: List<Char>,
        index: Int,
        matchedCount: Int = 0,
        onAllDone: (Boolean) -> Unit
    ) {
        if (!isContinuousRunning) {
            onAllDone(false)
            return
        }
        if (index >= letters.size) {
            onAllDone(matchedCount > 0)
            return
        }
        val target = findCheckableOptionNode(root, nodes, letters[index])
        if (target == null) {
            Log.d("AutoScannerService", "PG_KOMPLEKS target tidak ditemukan untuk opt=${letters[index]}")
            onAllDone(false)
            return
        }
        if (!target.isChecked) {
            val cRect = Rect()
            target.getBoundsInScreen(cRect)
            Log.d("AutoScannerService", "PG_KOMPLEKS click opt=${letters[index]} bounds=$cRect")
            clickChoiceNodeDirectOrGesture(target) { ok ->
                Log.d("AutoScannerService", "PG_KOMPLEKS click opt=${letters[index]} result=$ok")
                if (!ok) {
                    onAllDone(false)
                    return@clickChoiceNodeDirectOrGesture
                }
                mainHandler.postDelayed({
                    clickCheckBoxesSequentially(nodes, root, letters, index + 1, matchedCount + 1, onAllDone)
                }, 260L)
            }
        } else {
            clickCheckBoxesSequentially(nodes, root, letters, index + 1, matchedCount + 1, onAllDone)
        }
    }

    private fun findCheckableOptionNode(
        root: AccessibilityNodeInfo,
        nodes: List<ScannedNode>,
        letter: Char
    ): AccessibilityNodeInfo? {
        val textMatch = findMatchingTargetNode(nodes, letter, "")?.node
        if (textMatch != null) {
            if (textMatch.isCheckable) return textMatch
            // Cari saudara / anak checkable terdekat pada baris Y yang sama
            val tRect = Rect()
            textMatch.getBoundsInScreen(tRect)
            val checkables = ArrayList<AccessibilityNodeInfo>()
            collectCheckableNodes(root, checkables)
            checkables.minByOrNull { cb ->
                val cRect = Rect()
                cb.getBoundsInScreen(cRect)
                kotlin.math.abs(cRect.centerY() - tRect.centerY())
            }?.let { best ->
                val bRect = Rect()
                best.getBoundsInScreen(bRect)
                if (kotlin.math.abs(bRect.centerY() - tRect.centerY()) <= (tRect.height().coerceAtLeast(60))) {
                    return best
                }
            }
            return textMatch
        }
        val idx = letter.uppercaseChar() - 'A'
        val checkables = ArrayList<AccessibilityNodeInfo>()
        collectCheckableNodes(root, checkables)
        return if (idx in checkables.indices) checkables[idx] else null
    }

    private fun collectCheckableNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null || isOwnPackageBlocked(node)) return
        val cls = node.className?.toString().orEmpty()
        if (node.isCheckable || cls.contains("CheckBox", ignoreCase = true)) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            collectCheckableNodes(node.getChild(i), out)
        }
    }

    private fun executeTrueFalseRowClicks(
        root: AccessibilityNodeInfo,
        nodes: List<ScannedNode>,
        items: List<Pair<String, Boolean>>,
        index: Int,
        matchedCount: Int = 0,
        onAllDone: (Boolean) -> Unit
    ) {
        if (!isContinuousRunning) {
            onAllDone(false)
            return
        }
        if (index >= items.size) {
            onAllDone(matchedCount > 0)
            return
        }
        val (hint, isBenar) = items[index]
        val allChoiceBtns = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        collectChoiceWidgetsWithBounds(root, allChoiceBtns)

        // Cari baris pernyataan (berdasarkan teks hint jika bukan angka, atau baris radio button ke-index)
        val matchedStatement = if (hint.isNotBlank() && !hint.all { it.isDigit() }) {
            nodes.firstOrNull { it.text.contains(hint, ignoreCase = true) }
        } else {
            null
        }

        val targetButton: AccessibilityNodeInfo? = if (matchedStatement != null) {
            val qRect = matchedStatement.bounds
            val toleranceY = (qRect.height().coerceAtLeast(64))
            val rowButtons = allChoiceBtns
                .filter { (_, r) ->
                    r.centerX() > qRect.left &&
                        kotlin.math.abs(r.centerY() - qRect.centerY()) <= toleranceY
                }
                .sortedBy { it.second.left }
            val btnIdx = if (isBenar) 0 else 1
            rowButtons.getOrNull(btnIdx)?.first
        } else {
            // Kelompokkan radio button per baris Y dari atas ke bawah (2 tombol per baris: Benar, Salah)
            val rows = groupChoiceRowsByY(allChoiceBtns)
            val rowIdx = hint.toIntOrNull()?.minus(1)?.coerceAtLeast(0) ?: index
            val row = rows.getOrNull(rowIdx)
            val btnIdx = if (isBenar) 0 else 1
            row?.getOrNull(btnIdx)?.first
        }

        if (targetButton == null) {
            Log.d("AutoScannerService", "BENAR_SALAH target tidak ditemukan row=$index")
            onAllDone(false)
            return
        }
        if (!targetButton.isChecked) {
            val bRect = Rect()
            targetButton.getBoundsInScreen(bRect)
            Log.d("AutoScannerService", "BENAR_SALAH click row=$index isBenar=$isBenar bounds=$bRect")
            clickChoiceNodeDirectOrGesture(targetButton) { ok ->
                Log.d("AutoScannerService", "BENAR_SALAH click result=$ok")
                if (!ok) {
                    onAllDone(false)
                    return@clickChoiceNodeDirectOrGesture
                }
                mainHandler.postDelayed({
                    executeTrueFalseRowClicks(root, nodes, items, index + 1, matchedCount + 1, onAllDone)
                }, 260L)
            }
        } else {
            executeTrueFalseRowClicks(root, nodes, items, index + 1, matchedCount + 1, onAllDone)
        }
    }

    private fun collectChoiceWidgetsWithBounds(
        node: AccessibilityNodeInfo?,
        out: MutableList<Pair<AccessibilityNodeInfo, Rect>>
    ) {
        if (node == null || isOwnPackageBlocked(node)) return
        val cls = node.className?.toString().orEmpty()
        if (node.isCheckable ||
            cls.contains("RadioButton", ignoreCase = true) ||
            cls.contains("CheckBox", ignoreCase = true) ||
            cls.contains("CheckedTextView", ignoreCase = true)
        ) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                out.add(node to rect)
            }
        }
        for (i in 0 until node.childCount) {
            collectChoiceWidgetsWithBounds(node.getChild(i), out)
        }
    }

    private fun groupChoiceRowsByY(
        buttons: List<Pair<AccessibilityNodeInfo, Rect>>
    ): List<List<Pair<AccessibilityNodeInfo, Rect>>> {
        val sorted = buttons.sortedBy { it.second.centerY() }
        val rows = ArrayList<MutableList<Pair<AccessibilityNodeInfo, Rect>>>()
        for (item in sorted) {
            val lastRow = rows.lastOrNull()
            if (lastRow != null && kotlin.math.abs(lastRow.first().second.centerY() - item.second.centerY()) <= 45) {
                lastRow.add(item)
            } else {
                rows.add(mutableListOf(item))
            }
        }
        rows.forEach { row -> row.sortBy { it.second.left } }
        return rows
    }

    private fun proceedToNextOrFinish() {
        if (!isContinuousRunning || isPaused) return
        val root = rootInActiveWindow ?: run {
            scheduleNextLoopStep(1500L)
            return
        }

        clickNextButton(root) { clicked ->
            if (!isContinuousRunning || isPaused) return@clickNextButton
            if (clicked) {
                scheduleNextLoopStep(2000L)
                return@clickNextButton
            }

            val nodes = collectNodesDeep(root)
            val submitBtn = findButtonByKeywords(nodes, listOf("kumpulkan", "selesai", "finish", "submit"))
            if (submitBtn != null) {
                clickChoiceNodeDirectOrGesture(submitBtn) {
                    isContinuousRunning = false
                    broadcastAutoSolveState("Selesai! (Dikumpulkan)", null, false)
                }
                return@clickNextButton
            }

            isContinuousRunning = false
            broadcastAutoSolveState("Selesai!", null, false)
        }
    }

    private fun scheduleNextLoopStep(delayMs: Long) {
        if (!isContinuousRunning) return
        pendingLoopRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            pendingLoopRunnable = null
            runAutoSolveLoopStep()
        }
        pendingLoopRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || isOwnPackageBlocked(node)) return null
        val cls = node.className?.toString().orEmpty()
        if (node.isEditable || cls.contains("EditText", ignoreCase = true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findEditableNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun fillEditableNodeSafely(node: AccessibilityNodeInfo, answerText: String) {
        val clean = answerText.trim()
        if (clean.isEmpty()) return
        try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        } catch (_: Exception) {
        }
        var setOk = false
        try {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, clean)
            }
            setOk = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            setOk = false
        }
        if (!setOk) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Jawaban Uraian", clean))
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {
            }
        }
    }

    private fun hasChoiceWidgets(root: AccessibilityNodeInfo): Boolean {
        val out = ArrayList<AccessibilityNodeInfo>()
        collectChoiceWidgets(root, out)
        return out.size >= 2
    }

    private fun collectChoiceWidgets(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null || isOwnPackageBlocked(node)) return
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("RadioButton", ignoreCase = true) ||
            cls.contains("CheckBox", ignoreCase = true) ||
            cls.contains("CheckedTextView", ignoreCase = true)
        ) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            collectChoiceWidgets(node.getChild(i), out)
        }
    }

    private fun findMatchingTargetNodeWithFallback(
        root: AccessibilityNodeInfo,
        nodes: List<ScannedNode>,
        targetChar: Char?,
        targetOptionText: String
    ): AccessibilityNodeInfo? {
        findMatchingTargetNode(nodes, targetChar, targetOptionText)?.let { return it.node }
        if (targetChar != null) {
            val idx = targetChar.uppercaseChar() - 'A'
            val widgets = ArrayList<AccessibilityNodeInfo>()
            collectChoiceWidgets(root, widgets)
            if (idx in widgets.indices) {
                return widgets[idx]
            }
        }
        return null
    }

    private fun findButtonByKeywords(nodes: List<ScannedNode>, keywords: List<String>): AccessibilityNodeInfo? {
        return nodes.firstOrNull { sn ->
            val lower = sn.text.trim().lowercase(Locale.ROOT)
            keywords.any { kw -> lower == kw || lower.contains(kw) }
        }?.node
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
                val bounds = wm?.maximumWindowMetrics?.bounds
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            } catch (_: Exception) {
            }
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun clickNextButton(root: AccessibilityNodeInfo, onComplete: (Boolean) -> Unit) {
        val (screenWidth, screenHeight) = getScreenDimensions()
        val minCenterY = screenHeight * 0.80f
        val minCenterX = screenWidth * 0.75f
        val leftGuardX = screenWidth * 0.30f
        val midMinX = screenWidth * 0.40f
        val midMaxX = screenWidth * 0.60f

        val candidates = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        collectClickableNodes(root, candidates)

        // Cari tombol Next (>) di area kanan bawah; blokir zona kiri (<30%) dan tengah (~50%)
        val nextNode = candidates
            .filter { (node, rect) ->
                val cx = rect.centerX().toFloat()
                val cy = rect.centerY().toFloat()
                node.isClickable &&
                    rect.width() > 12 &&
                    rect.height() > 12 &&
                    cx >= leftGuardX &&
                    !(cx in midMinX..midMaxX) &&
                    cy > minCenterY &&
                    cx > minCenterX
            }
            .maxByOrNull { (_, rect) -> rect.centerX() }
            ?.first

        if (nextNode != null) {
            val rect = Rect()
            nextNode.getBoundsInScreen(rect)
            Log.d("AutoScannerService", "clickNextButton: spatial node bounds=$rect screen=${screenWidth}x${screenHeight}")
            clickChoiceNodeDirectOrGesture(nextNode, onComplete)
            return
        }

        // Fallback Blind Tap jika node panah kanan bawah tidak terdeteksi
        val blindX = (screenWidth * 0.85f).coerceIn(1f, (screenWidth - 1).coerceAtLeast(1).toFloat())
        val blindY = (screenHeight * 0.90f).coerceIn(1f, (screenHeight - 1).coerceAtLeast(1).toFloat())
        Log.d("AutoScannerService", "clickNextButton: Blind Tap ($blindX, $blindY) screen=${screenWidth}x${screenHeight}")
        dispatchBlindTap(blindX, blindY, onComplete)
    }

    private fun dispatchBlindTap(x: Float, y: Float, onComplete: (Boolean) -> Unit) {
        dispatchTapGesture(x, y, 60L, onComplete)
    }

    private fun collectClickableNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<Pair<AccessibilityNodeInfo, Rect>>
    ) {
        if (node == null || isOwnPackageBlocked(node)) return
        if (node.isClickable && node.isVisibleToUser) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            out.add(node to rect)
        }
        for (i in 0 until node.childCount) {
            collectClickableNodes(node.getChild(i), out)
        }
    }

    private fun checkAndAutoAnswerDebounced() {
        if (isScanningOrAnswering) return
        val now = System.currentTimeMillis()
        val minCooldown = if (prefs.autoAnswerDelayMs == Prefs.DELAY_RANDOM) {
            AUTO_DEBOUNCE_MS
        } else {
            prefs.autoAnswerDelayMs.toLong().coerceAtLeast(AUTO_DEBOUNCE_MS)
        }
        if (now - lastAnswerTimeMs < minCooldown) return
        triggerAutoAnswer(fromAutoEvent = true) { _, _ -> }
    }

    fun triggerAutoAnswer(fromAutoEvent: Boolean = false, onDone: (Boolean, String) -> Unit) {
        if (!::prefs.isInitialized) prefs = Prefs(this)
        if (isScanningOrAnswering) {
            onDone(false, "Pemindaian sebelumnya masih berjalan.")
            return
        }
        val root = rootInActiveWindow ?: run {
            onDone(false, "Tidak dapat mengakses konten layar aktif.")
            return
        }

        isScanningOrAnswering = true
        emitStatus("Memindai node layar secara mendalam...")

        val initialNodes = collectNodesDeep(root)
        val stitchedTexts = LinkedHashSet<String>()
        initialNodes.forEach { stitchedTexts.add(it.text) }

        val initialText = stitchedTexts.joinToString("\n")
        val initialParsed = extractQuestionAndOptions(initialNodes, initialText)

        if (!needsFallbackScroll(initialNodes, initialParsed.first)) {
            processExtractedContent(
                fullStitchedText = initialText,
                parsedQuestion = initialParsed.first,
                fromAutoEvent = fromAutoEvent,
                onDone = onDone
            )
            return
        }

        emitStatus("Teks terpotong/sedikit, melakukan fallback auto-scroll...")
        performFallbackScrollAndStitch(
            stitchedTexts = stitchedTexts,
            scrollHistory = ArrayList(),
            step = 0
        ) { finalText, scrollHistory ->
            restoreScrollPosition(scrollHistory) {
                val freshRoot = rootInActiveWindow
                val freshNodes = if (freshRoot != null) collectNodesDeep(freshRoot) else initialNodes
                val parsed = extractQuestionAndOptions(freshNodes, finalText)
                processExtractedContent(
                    fullStitchedText = finalText,
                    parsedQuestion = parsed.first,
                    fromAutoEvent = fromAutoEvent,
                    onDone = onDone
                )
            }
        }
    }

    private fun collectNodesDeep(root: AccessibilityNodeInfo): List<ScannedNode> {
        allowOwnPackageNodes = (root.packageName?.toString() == packageName)
        val out = ArrayList<ScannedNode>()
        val seenKeys = HashSet<String>()
        traverseNodesDeep(root, out, seenKeys)
        return out
    }

    private fun isOwnPackageBlocked(node: AccessibilityNodeInfo): Boolean {
        return !allowOwnPackageNodes && node.packageName?.toString() == packageName
    }

    private fun traverseNodesDeep(
        node: AccessibilityNodeInfo?,
        out: MutableList<ScannedNode>,
        seenKeys: MutableSet<String>
    ) {
        if (node == null) return
        if (isOwnPackageBlocked(node)) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val effectiveText = if (text.isNotEmpty()) text else desc

        if (effectiveText.isNotEmpty()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val key = "$effectiveText|${rect.left},${rect.top},${rect.right},${rect.bottom}"
            if (seenKeys.add(key)) {
                out.add(ScannedNode(node, effectiveText, rect, node.isVisibleToUser))
            }
        }

        for (i in 0 until node.childCount) {
            traverseNodesDeep(node.getChild(i), out, seenKeys)
        }
    }

    private fun needsFallbackScroll(nodes: List<ScannedNode>, question: AbcdQuestion?): Boolean {
        if (nodes.isEmpty() || question == null) return false
        val hasEllipsis = nodes.any {
            it.text.endsWith("...") || it.text.endsWith("…")
        }
        if (hasEllipsis) return true
        val totalChars = nodes.sumOf { it.text.length }
        if (question.options.size in 1..3 && totalChars < 600) return true
        return false
    }

    private fun performFallbackScrollAndStitch(
        stitchedTexts: LinkedHashSet<String>,
        scrollHistory: MutableList<ScrollStepRecord>,
        step: Int,
        onComplete: (String, List<ScrollStepRecord>) -> Unit
    ) {
        if (step >= MAX_SCROLL_STEPS) {
            onComplete(stitchedTexts.joinToString("\n"), scrollHistory)
            return
        }
        val root = rootInActiveWindow
        if (root == null) {
            onComplete(stitchedTexts.joinToString("\n"), scrollHistory)
            return
        }

        scrollForwardOnce(root) { scrolled, usedNodeAction ->
            if (!scrolled) {
                onComplete(stitchedTexts.joinToString("\n"), scrollHistory)
                return@scrollForwardOnce
            }
            scrollHistory.add(ScrollStepRecord(usedNodeAction))
            mainHandler.postDelayed({
                val nextRoot = rootInActiveWindow
                if (nextRoot == null) {
                    onComplete(stitchedTexts.joinToString("\n"), scrollHistory)
                    return@postDelayed
                }
                val nextNodes = collectNodesDeep(nextRoot)
                var addedNew = 0
                for (item in nextNodes) {
                    if (stitchedTexts.add(item.text)) {
                        addedNew++
                    }
                }
                val stillTruncated = nextNodes.any { it.text.endsWith("...") || it.text.endsWith("…") }
                if (addedNew == 0 && !stillTruncated) {
                    onComplete(stitchedTexts.joinToString("\n"), scrollHistory)
                } else {
                    performFallbackScrollAndStitch(stitchedTexts, scrollHistory, step + 1, onComplete)
                }
            }, SCROLL_SETTLE_DELAY_MS)
        }
    }

    private fun scrollForwardOnce(
        root: AccessibilityNodeInfo,
        onDone: (Boolean, Boolean) -> Unit
    ) {
        val scrollable = findScrollableNode(root, forward = true)
        if (scrollable != null && scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            onDone(true, true)
            return
        }
        dispatchVerticalSwipe(startYRatio = 0.80f, endYRatio = 0.20f) { ok ->
            onDone(ok, false)
        }
    }

    private fun restoreScrollPosition(
        scrollHistory: List<ScrollStepRecord>,
        index: Int = scrollHistory.lastIndex,
        onFinished: () -> Unit
    ) {
        if (index < 0) {
            onFinished()
            return
        }
        val record = scrollHistory[index]
        val root = rootInActiveWindow
        if (record.usedNodeAction && root != null) {
            val scrollable = findScrollableNode(root, forward = false)
            if (scrollable != null && scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                mainHandler.postDelayed({
                    restoreScrollPosition(scrollHistory, index - 1, onFinished)
                }, RESTORE_SCROLL_DELAY_MS)
                return
            }
        }
        dispatchVerticalSwipe(startYRatio = 0.20f, endYRatio = 0.80f) {
            mainHandler.postDelayed({
                restoreScrollPosition(scrollHistory, index - 1, onFinished)
            }, RESTORE_SCROLL_DELAY_MS)
        }
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo?, forward: Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.packageName?.toString() != packageName) {
            val targetAction = if (forward) {
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
            }
            if (node.isScrollable || node.actionList.contains(targetAction)) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val found = findScrollableNode(node.getChild(i), forward)
            if (found != null) return found
        }
        return null
    }

    private fun dispatchVerticalSwipe(
        startYRatio: Float,
        endYRatio: Float,
        onDone: (Boolean) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            onDone(false)
            return
        }
        val (screenWidth, screenHeight) = getScreenDimensions()
        val x = (screenWidth * 0.50f).coerceIn(1f, (screenWidth - 1).coerceAtLeast(1).toFloat())
        val startY = (screenHeight * startYRatio).coerceIn(1f, (screenHeight - 1).coerceAtLeast(1).toFloat())
        val endY = (screenHeight * endYRatio).coerceIn(1f, (screenHeight - 1).coerceAtLeast(1).toFloat())

        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 380L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onDone(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                onDone(false)
            }
        }, null)
        if (!ok) onDone(false)
    }

    private fun extractQuestionAndOptions(
        nodes: List<ScannedNode>,
        stitchedText: String
    ): Pair<AbcdQuestion?, Map<Char, ScannedNode>> {
        if (nodes.isEmpty()) return Pair(null, emptyMap())

        val optionRegex = Regex("""^[\(\[]?([A-Ea-e])[\)\]\.\:\-]\s*(.*)$""")
        val optionNodes = LinkedHashMap<Char, ScannedNode>()
        val optionsMap = LinkedHashMap<Char, String>()
        val nonOptionTexts = ArrayList<String>()

        for (item in nodes) {
            val match = optionRegex.find(item.text)
            if (match != null) {
                val optChar = match.groupValues[1].uppercase(Locale.ROOT)[0]
                val optVal = match.groupValues[2].trim().ifEmpty { item.text }
                optionNodes.putIfAbsent(optChar, item)
                optionsMap.putIfAbsent(optChar, optVal)
            } else {
                nonOptionTexts.add(item.text)
            }
        }

        if (optionsMap.size < 2) {
            for (i in 0 until nodes.size - 1) {
                val cur = nodes[i].text.trim()
                if (cur.length in 1..2 && cur.first().isLetter()) {
                    val c = cur.first().uppercaseChar()
                    if (c in 'A'..'E' && !optionNodes.containsKey(c)) {
                        val next = nodes[i + 1]
                        optionNodes[c] = next
                        optionsMap[c] = next.text.trim()
                    }
                }
            }
        }

        val parsed = if (optionsMap.size >= 2) {
            val stem = nonOptionTexts.filter { it.length > 4 }.joinToString("\n").trim()
                .ifEmpty { stitchedText.trim() }
            AbcdQuestion(questionText = stem, options = optionsMap, rawText = stitchedText)
        } else {
            AbcdSolver.parseFromText(stitchedText)
        }

        return Pair(parsed, optionNodes)
    }

    private fun processExtractedContent(
        fullStitchedText: String,
        parsedQuestion: AbcdQuestion?,
        fromAutoEvent: Boolean,
        onDone: (Boolean, String) -> Unit
    ) {
        val cleanText = fullStitchedText.trim()
        if (cleanText.length < 5) {
            isScanningOrAnswering = false
            onDone(false, "Tidak ada teks soal yang terbaca di layar.")
            return
        }

        val stemKey = parsedQuestion?.questionText ?: cleanText
        val rootNow = rootInActiveWindow
        val (sw, sh) = getScreenDimensions()
        val forceVisualScan = (rootNow != null && hasLargeImageView(rootNow, sw, sh)) || cleanText.length < 20
        // Pengaman Resume State: Abaikan teks statis/pendek (<20) atau layar dengan ImageView besar
        if (!forceVisualScan &&
            stemKey.length >= 20 &&
            (stemKey == lastQuestionStem || stemKey == lastQuestionText)
        ) {
            Log.d("AutoScannerService", "Resume: Soal sama dengan yang barusan dijawab. Langsung cari tombol Next.")
            isScanningOrAnswering = false
            mainHandler.postDelayed({ proceedToNextOrFinish() }, 400L)
            onDone(true, "Soal sudah dijawab, lanjut.")
            return
        }
        if (fromAutoEvent && stemKey == lastQuestionStem && System.currentTimeMillis() - lastAnswerTimeMs < AUTO_DEBOUNCE_MS) {
            isScanningOrAnswering = false
            onDone(false, "Soal ini baru saja dipindai.")
            return
        }

        val preApiDelayMs = if (prefs.antiDetectEnabled) {
            Random.nextLong(350L, 1250L)
        } else {
            0L
        }

        if (preApiDelayMs > 0L) {
            emitStatus("Anti Detek aktif: jeda acak ${preApiDelayMs}ms sebelum kirim ke 9Router...")
        } else {
            emitStatus("Mengirim teks layar ke AI (9Router)...")
        }

        mainHandler.postDelayed({
            solveWithAiOrFallback(cleanText, parsedQuestion) { solution ->
                isScanningOrAnswering = false
                onAnswerResultListener?.invoke(solution)

                if (!solution.ok) {
                    onDone(false, solution.error ?: "Gagal menentukan jawaban.")
                    return@solveWithAiOrFallback
                }

                lastQuestionStem = stemKey
                lastQuestionText = stemKey
                lastAnswerTimeMs = System.currentTimeMillis()
                answeredCount++
                onProgressUpdateListener?.invoke(answeredCount, totalQuestionsEstimate)

                copyToClipboard(solution)

                if (prefs.autoAnswerMode == Prefs.MODE_KEY_ONLY) {
                    val label = solution.selectedOption?.toString() ?: solution.optionText.take(24)
                    emitStatus("Mode Kunci & Salin: [$label] tersalin ke papan klip.")
                    onDone(true, "Kunci [$label] disalin ke papan klip.")
                    return@solveWithAiOrFallback
                }

                val clickDelayMs = resolveClickDelayMs()
                val targetLabel = solution.selectedOption?.toString() ?: solution.optionText.take(24)
                emitStatus("Menunggu jeda klik ${formatDelay(clickDelayMs)} untuk memilih [$targetLabel]...")

                pendingClickRunnable?.let { mainHandler.removeCallbacks(it) }
                val runnable = Runnable {
                    pendingClickRunnable = null
                    val freshRoot = rootInActiveWindow
                    if (freshRoot == null) {
                        onDone(false, "Jendela aktif hilang sebelum klik [$targetLabel].")
                        return@Runnable
                    }
                    val freshNodes = collectNodesDeep(freshRoot)
                    val targetNode = findMatchingTargetNode(
                        nodes = freshNodes,
                        targetChar = solution.selectedOption,
                        targetOptionText = solution.optionText
                    )
                    if (targetNode == null) {
                        onDone(false, "Kunci [$targetLabel] disalin, node opsi tidak ditemukan di layar.")
                        return@Runnable
                    }
                    clickNodeWithHumanization(targetNode.node) { clicked ->
                        val statusMsg = if (clicked) {
                            "Berhasil klik [$targetLabel] (${targetNode.text.take(36)})"
                        } else {
                            "Gagal klik [$targetLabel]; kunci tetap disalin ke papan klip."
                        }
                        emitStatus(statusMsg)
                        onDone(clicked, statusMsg)
                    }
                }
                pendingClickRunnable = runnable
                mainHandler.postDelayed(runnable, clickDelayMs)
            }
        }, preApiDelayMs)
    }

    private fun solveWithAiOrFallback(
        fullStitchedText: String,
        parsedQuestion: AbcdQuestion?,
        onDone: (AbcdSolutionResult) -> Unit
    ) {
        if (parsedQuestion != null && parsedQuestion.options.size >= 2) {
            AbcdSolver.solve(parsedQuestion, prefs, onDone)
            return
        }

        if (!AiRouterClient.hasConfiguredEndpoint(prefs)) {
            onDone(AbcdSolutionResult(ok = false, error = "Tidak ada opsi A/B/C/D terdeteksi dan API 9Router belum dikonfigurasi."))
            return
        }

        val prompt = """
Berikut adalah teks lengkap hasil pemindaian layar soal ujian/kuis:
---
${fullStitchedText.take(1900)}
---

Tugasmu:
1. Tentukan soal utama dan pilih jawaban paling benar (huruf A/B/C/D/E jika ada pilihan, atau teks opsi jawaban yang tepat).
2. Jawab WAJIB dalam 3 baris berikut:
KUNCI: [Huruf pilihan atau jawaban singkat]
JAWABAN_TEKS: [Teks persis pilihan/jawaban di layar]
PENJELASAN: [Penjelasan singkat 1-2 kalimat]
""".trimIndent()

        AiRouterClient.askQuestion(prefs, prompt) { res ->
            if (!res.ok || res.text.isBlank()) {
                onDone(AbcdSolutionResult(ok = false, error = res.error.ifBlank { "Respons AI kosong" }))
                return@askQuestion
            }
            val parsedResult = parseFreeformAiResponse(res.text)
            onDone(parsedResult)
        }
    }

    private fun parseFreeformAiResponse(aiText: String): AbcdSolutionResult {
        val clean = aiText.trim()
        val keyMatch = Regex("""KUNCI\s*:\s*[\(\[]?([A-Ea-e])[\)\]\.]?""", RegexOption.IGNORE_CASE).find(clean)
        val letter = keyMatch?.groupValues?.get(1)?.uppercase(Locale.ROOT)?.firstOrNull()

        val textMatch = Regex("""JAWABAN_TEKS\s*:\s*(.+)""", RegexOption.IGNORE_CASE).find(clean)
        val rawAnswerText = textMatch?.groupValues?.get(1)?.trim()
            ?: Regex("""KUNCI\s*:\s*(.+)""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)?.trim()
            ?: clean.lineSequence().firstOrNull().orEmpty()

        val explMatch = Regex("""PENJELASAN\s*:\s*([\s\S]+)""", RegexOption.IGNORE_CASE).find(clean)
        val expl = explMatch?.groupValues?.get(1)?.trim() ?: clean

        return AbcdSolutionResult(
            ok = true,
            selectedOption = letter,
            optionText = rawAnswerText,
            explanation = expl,
            source = "AI (9Router)"
        )
    }

    private fun findMatchingTargetNode(
        nodes: List<ScannedNode>,
        targetChar: Char?,
        targetOptionText: String
    ): ScannedNode? {
        val cleanOptText = targetOptionText.trim().lowercase(Locale.ROOT)
        if (targetChar != null) {
            val upper = targetChar.uppercaseChar()
            val optionPattern = Regex("""^[\(\[]?${upper}[\)\]\.\:\-](\s|$)""", RegexOption.IGNORE_CASE)
            nodes.firstOrNull { optionPattern.containsMatchIn(it.text) }?.let { return it }

            for (i in 0 until nodes.size - 1) {
                val cur = nodes[i].text.trim()
                if (cur.equals(upper.toString(), ignoreCase = true) || cur.equals("$upper.", ignoreCase = true)) {
                    return nodes[i + 1]
                }
            }
        }

        if (cleanOptText.length >= 2) {
            nodes.firstOrNull { it.text.trim().equals(cleanOptText, ignoreCase = true) }?.let { return it }
            nodes.firstOrNull { it.text.trim().lowercase(Locale.ROOT).contains(cleanOptText) }?.let { return it }
            nodes.firstOrNull {
                val nt = it.text.trim().lowercase(Locale.ROOT)
                nt.length >= 4 && cleanOptText.contains(nt)
            }?.let { return it }
        }

        return null
    }

    private fun resolveClickDelayMs(): Long {
        return if (prefs.autoAnswerDelayMs == Prefs.DELAY_RANDOM) {
            Random.nextLong(20_000L, 180_000L)
        } else {
            prefs.autoAnswerDelayMs.toLong().coerceAtLeast(0L)
        }
    }

    private fun formatDelay(ms: Long): String {
        return if (ms >= 1000L) String.format(Locale.US, "%.1fs", ms / 1000.0) else "${ms}ms"
    }

    private fun resolveTapBounds(node: AccessibilityNodeInfo): Rect? {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) return rect
        var parent = node.parent
        while (parent != null) {
            parent.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) return rect
            parent = parent.parent
        }
        return null
    }

    private fun dispatchTapGesture(
        tapX: Float,
        tapY: Float,
        durationMs: Long,
        onComplete: (Boolean) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            onComplete(false)
            return
        }
        val path = Path().apply { moveTo(tapX, tapY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onComplete(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                onComplete(false)
            }
        }, null)
        if (!dispatched) {
            onComplete(false)
        }
    }

    private fun clickChoiceNodeDirectOrGesture(node: AccessibilityNodeInfo, onComplete: (Boolean) -> Unit) {
        val rect = resolveTapBounds(node)
        if (rect == null) {
            onComplete(false)
            return
        }
        val (screenWidth, screenHeight) = getScreenDimensions()
        val tapX = rect.centerX().toFloat().coerceIn(1f, (screenWidth - 1).coerceAtLeast(1).toFloat())
        val tapY = rect.centerY().toFloat().coerceIn(1f, (screenHeight - 1).coerceAtLeast(1).toFloat())
        dispatchTapGesture(tapX, tapY, 50L, onComplete)
    }

    private fun clickNodeWithHumanization(node: AccessibilityNodeInfo, onComplete: (Boolean) -> Unit) {
        val rect = resolveTapBounds(node)
        if (rect == null) {
            onComplete(false)
            return
        }
        val (screenWidth, screenHeight) = getScreenDimensions()
        val jitterX = Random.nextInt(-10, 10)
        val jitterY = Random.nextInt(-10, 10)
        val tapX = (rect.centerX() + jitterX).coerceIn(1, (screenWidth - 1).coerceAtLeast(1)).toFloat()
        val tapY = (rect.centerY() + jitterY).coerceIn(1, (screenHeight - 1).coerceAtLeast(1)).toFloat()
        val duration = Random.nextLong(65L, 115L)
        dispatchTapGesture(tapX, tapY, duration, onComplete)
    }

    private fun copyToClipboard(solution: AbcdSolutionResult) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val header = if (solution.selectedOption != null) {
            "🎯 Kunci: [${solution.selectedOption}] ${solution.optionText}"
        } else {
            "🎯 Jawaban: ${solution.optionText}"
        }
        val fullText = buildString {
            append(header)
            if (solution.explanation.isNotBlank()) {
                append("\nPenjelasan: ").append(solution.explanation)
            }
        }
        cm.setPrimaryClip(ClipData.newPlainText("Hasil Pindai AI", fullText))
    }

    private fun emitStatus(msg: String) {
        mainHandler.post { onStatusMessageListener?.invoke(msg) }
    }

    private fun isLongQuestionDetected(
        root: AccessibilityNodeInfo,
        nodes: List<ScannedNode>
    ): Boolean {
        val (screenWidth, screenHeight) = getScreenDimensions()
        val hasScrollable = findScrollableQuestionNode(root, screenWidth, screenHeight) != null
        val hasTruncatedText = nodes.any { it.text.endsWith("...") || it.text.endsWith("…") }
        val hasNextOrSubmit = hasBottomNavActionOnScreen(root, screenWidth, screenHeight)
        return hasScrollable || hasTruncatedText || !hasNextOrSubmit
    }

    private fun findScrollableQuestionNode(
        node: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        if (node == null || isOwnPackageBlocked(node)) return null
        if (node.isVisibleToUser) {
            val canScroll = node.isScrollable ||
                node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            if (canScroll) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() >= (screenWidth * 0.35f) && rect.height() >= (screenHeight * 0.20f)) {
                    return node
                }
            }
        }
        for (i in 0 until node.childCount) {
            val found = findScrollableQuestionNode(node.getChild(i), screenWidth, screenHeight)
            if (found != null) return found
        }
        return null
    }

    private fun hasBottomNavActionOnScreen(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val minCenterY = screenHeight * 0.80f
        val minCenterX = screenWidth * 0.75f
        val leftGuardX = screenWidth * 0.30f
        val midMinX = screenWidth * 0.40f
        val midMaxX = screenWidth * 0.60f

        val clickableNodes = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        collectClickableNodes(root, clickableNodes)
        val hasSpatialNext = clickableNodes.any { (node, rect) ->
            val cx = rect.centerX().toFloat()
            val cy = rect.centerY().toFloat()
            node.isClickable &&
                rect.width() > 12 &&
                rect.height() > 12 &&
                cx >= leftGuardX &&
                !(cx in midMinX..midMaxX) &&
                cy > minCenterY &&
                cx > minCenterX
        }
        if (hasSpatialNext) return true

        val nodes = collectNodesDeep(root)
        return findButtonByKeywords(nodes, listOf("berikutnya", "next", "lanjut", "kumpulkan")) != null
    }

    private fun captureLongScreen(
        root: AccessibilityNodeInfo,
        onResult: (Bitmap?) -> Unit
    ) {
        captureFullScreenBitmap { bitmapTop ->
            if (!isContinuousRunning || isPaused) {
                if (bitmapTop != null && !bitmapTop.isRecycled) bitmapTop.recycle()
                onResult(null)
                return@captureFullScreenBitmap
            }
            if (bitmapTop == null) {
                onResult(null)
                return@captureFullScreenBitmap
            }

            val currentRoot = rootInActiveWindow ?: root
            val (screenWidth, screenHeight) = getScreenDimensions()
            val scrollable = findScrollableQuestionNode(currentRoot, screenWidth, screenHeight)
            val nodeScrolled = scrollable?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true

            val proceedAfterScroll: (Boolean) -> Unit = { usedNodeAction ->
                mainHandler.postDelayed({
                    if (!isContinuousRunning || isPaused) {
                        if (!bitmapTop.isRecycled) bitmapTop.recycle()
                        onResult(null)
                        return@postDelayed
                    }
                    captureFullScreenBitmap { bitmapBottom ->
                        if (!isContinuousRunning || isPaused) {
                            if (!bitmapTop.isRecycled) bitmapTop.recycle()
                            if (bitmapBottom != null && !bitmapBottom.isRecycled) bitmapBottom.recycle()
                            onResult(null)
                            return@captureFullScreenBitmap
                        }
                        if (bitmapBottom == null) {
                            scrollBackToTop(usedNodeAction) {
                                onResult(bitmapTop)
                            }
                            return@captureFullScreenBitmap
                        }

                        // Scroll kembali ke atas agar posisi soal rapi setelah kedua screenshot terambil
                        scrollBackToTop(usedNodeAction) {
                            loopExecutor.execute {
                                val bitmapStitched = try {
                                    stitchBitmapsVertically(bitmapTop, bitmapBottom)
                                } catch (t: Throwable) {
                                    Log.e("AutoScannerService", "Gagal gabung bitmap vertikal", t)
                                    null
                                } finally {
                                    if (!bitmapTop.isRecycled) bitmapTop.recycle()
                                    if (!bitmapBottom.isRecycled) bitmapBottom.recycle()
                                }
                                mainHandler.post { onResult(bitmapStitched) }
                            }
                        }
                    }
                }, 2000L)
            }

            if (nodeScrolled) {
                proceedAfterScroll(true)
            } else {
                dispatchVerticalSwipe(startYRatio = 0.80f, endYRatio = 0.20f) {
                    proceedAfterScroll(false)
                }
            }
        }
    }

    private fun scrollBackToTop(usedNodeAction: Boolean, onFinished: () -> Unit) {
        val root = rootInActiveWindow
        if (usedNodeAction && root != null) {
            val (screenWidth, screenHeight) = getScreenDimensions()
            val scrollable = findScrollableQuestionNode(root, screenWidth, screenHeight)
            if (scrollable != null && scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                mainHandler.postDelayed(onFinished, RESTORE_SCROLL_DELAY_MS)
                return
            }
        }
        dispatchVerticalSwipe(startYRatio = 0.20f, endYRatio = 0.80f) {
            mainHandler.postDelayed(onFinished, RESTORE_SCROLL_DELAY_MS)
        }
    }

    private fun stitchBitmapsVertically(bitmapTop: Bitmap, bitmapBottom: Bitmap): Bitmap {
        val width = maxOf(bitmapTop.width, bitmapBottom.width).coerceAtLeast(1)
        val height = (bitmapTop.height + bitmapBottom.height).coerceAtLeast(1)
        val bitmapStitched = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmapStitched)
        canvas.drawBitmap(bitmapTop, 0f, 0f, null)
        canvas.drawBitmap(bitmapBottom, 0f, bitmapTop.height.toFloat(), null)
        return bitmapStitched
    }

    /**
     * Tangkap layar penuh senyap (Android 11+) tanpa dialog "Bagikan layar" untuk dikirim ke AI Chat.
     */
    fun captureFullScreenBitmap(onResult: (Bitmap?) -> Unit) {
        captureSoftScreenBitmap(onResult)
    }

    /**
     * Tangkap layar senyap (Android 11+) tanpa dialog "Bagikan layar".
     */
    fun captureRegionSilent(cropX: Int, cropY: Int, cropW: Int, cropH: Int, onFallback: () -> Unit) {
        captureRegionSilentBitmap(cropX, cropY, cropW, cropH) { cropped ->
            if (cropped != null) {
                ScreenOcrProcessor.processCroppedBitmap(applicationContext, cropped)
            } else {
                onFallback()
            }
        }
    }

    fun captureRegionSilentBitmap(
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
        onResult: (Bitmap?) -> Unit
    ) {
        captureSoftScreenBitmap { softBitmap ->
            if (softBitmap == null) {
                onResult(null)
                return@captureSoftScreenBitmap
            }
            try {
                val safeX = cropX.coerceIn(0, softBitmap.width - 1)
                val safeY = cropY.coerceIn(0, softBitmap.height - 1)
                val safeW = cropW.coerceAtMost(softBitmap.width - safeX).coerceAtLeast(1)
                val safeH = cropH.coerceAtMost(softBitmap.height - safeY).coerceAtLeast(1)
                val cropped = Bitmap.createBitmap(softBitmap, safeX, safeY, safeW, safeH)
                softBitmap.recycle()
                onResult(cropped)
            } catch (e: Exception) {
                e.printStackTrace()
                if (!softBitmap.isRecycled) softBitmap.recycle()
                onResult(null)
            }
        }
    }

    private fun captureSoftScreenBitmap(onResult: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(null)
            return
        }
        mainHandler.postDelayed({
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                screenshot.hardwareBuffer.close()
                                if (hwBitmap != null) {
                                    val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBitmap.recycle()
                                    onResult(softBitmap)
                                } else {
                                    onResult(null)
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                                onResult(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            onResult(null)
                        }
                    }
                )
            } catch (e: Exception) {
                e.printStackTrace()
                onResult(null)
            }
        }, 120)
    }

    private fun hasLargeImageView(
        node: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (node == null || isOwnPackageBlocked(node)) return false
        val cls = node.className?.toString().orEmpty()
        if (node.isVisibleToUser &&
            (cls.contains("ImageView", ignoreCase = true) || cls.endsWith(".Image", ignoreCase = true))
        ) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() >= (screenWidth * 0.25f) && rect.height() >= (screenHeight * 0.12f)) {
                return true
            }
        }
        for (i in 0 until node.childCount) {
            if (hasLargeImageView(node.getChild(i), screenWidth, screenHeight)) return true
        }
        return false
    }

    private fun extractQuestionStem(screenText: String): String {
        val parsed = AbcdSolver.parseFromText(screenText)?.questionText?.trim()
        if (!parsed.isNullOrBlank() && parsed.length >= 20) return parsed
        val staticHeaderRegex = Regex("""^(no\.?\s*\d+(/\d+)?|\d{1,2}:\d{2}(:\d{2})?|ragu-ragu\??|pilih jawaban.*)$""", RegexOption.IGNORE_CASE)
        val lines = screenText.lines().map { it.trim() }.filter { it.length > 3 }
        val candidate = lines.filter { line ->
            !line.startsWith("A.", ignoreCase = true) &&
            !line.startsWith("B.", ignoreCase = true) &&
            !line.startsWith("C.", ignoreCase = true) &&
            !line.startsWith("D.", ignoreCase = true) &&
            !line.startsWith("E.", ignoreCase = true) &&
            !line.equals("Berikutnya", ignoreCase = true) &&
            !line.equals("Next", ignoreCase = true) &&
            !line.equals("Kumpulkan", ignoreCase = true) &&
            !staticHeaderRegex.matches(line)
        }.take(3).joinToString(" ").trim()
        return candidate
    }
}
