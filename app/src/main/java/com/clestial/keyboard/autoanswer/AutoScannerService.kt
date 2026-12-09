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
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import java.lang.ref.WeakReference
import com.clestial.keyboard.ClestialIME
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
import org.json.JSONArray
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
        private const val LONG_SCREEN_RENDER_DELAY_MS = 1500L
        private const val RESTORE_SCROLL_DELAY_MS = 320L
        private const val EDIT_TEXT_FOCUS_DELAY_MS = 800L
        private const val AUTO_DEBOUNCE_MS = 1800L
        private const val PIN_BYPASS_COOLDOWN_MS = 2500L
        private const val EXAM_FORMAT_RULES =
            "Format wajib:\n" +
                "[TIPE: PG|PG_KOMPLEKS|BENAR_SALAH|ISIAN]\n" +
                "[KUNCI] <jawaban>\n" +
                "Aturan khusus [KUNCI]:\n" +
                "- PG: 1 huruf saja (misal A) | <alasan singkat>\n" +
                "- PG_KOMPLEKS: semua huruf benar dipisah koma (misal A,C) | <alasan singkat>\n" +
                "- BENAR_SALAH: WAJIB jawab SEMUA baris pernyataan berurutan dari atas ke bawah dipisah koma (misal 1:Benar, 2:Salah) | <alasan singkat>\n" +
                "- ISIAN: WAJIB tulis jawaban beserta cara/penjelasan lengkap (jangan hanya hasil akhir). Jika soal hitungan/Matematika/IPA, gunakan format:\n" +
                "Diketahui: ...\n" +
                "Ditanya: ...\n" +
                "Dijawab: <rumus, langkah perhitungan, dan hasil akhir>\n" +
                "Jika soal teori/uraian, jelaskan alasan dan kesimpulannya secara runtut."
    }

    private lateinit var prefs: Prefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var immersiveOverlayView: View? = null

    // Trigger Bubble melayang di AccessibilityService (Flags 100% sama dengan Pop-up Navigasi)
    private var triggerBubbleView: View? = null
    private var triggerBubbleParams: WindowManager.LayoutParams? = null
    private var isBubbleShowing = false
    @Volatile
    private var isBubbleSuppressedForIme = false
    private val restoreBubbleWatchdog = Runnable {
        if (isBubbleSuppressedForIme && ClestialIME.instance?.isInputViewShown != true) {
            setTriggerBubbleSuppressedForIme(false)
        }
    }
    private val audioManager by lazy {
        getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    private var lastObservedMusicVolume = -1
    private var isVolumeObserverRegistered = false
    private val volumeObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            super.onChange(selfChange, uri)
            val currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val isVolumeUri = uri?.toString()?.contains("volume", ignoreCase = true) == true
            if (!isVolumeUri && currentVolume == lastObservedMusicVolume) return
            lastObservedMusicVolume = currentVolume

            if (currentVolume > 0) {
                hideTriggerBubble()
                if (isContinuousRunning) {
                    stopAutoSolveLoop()
                    Toast.makeText(this@AutoScannerService, "Sistem Sembunyi", Toast.LENGTH_SHORT).show()
                }
            } else {
                showTriggerBubble()
            }
        }
    }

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
            .sslSocketFactory(AiRouterClient.insecureSslSocketFactory, AiRouterClient.insecureTrustManager)
            .hostnameVerifier(AiRouterClient.insecureHostnameVerifier)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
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

    @Volatile
    private var isServiceBound = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceBound = true
        instance = this
        prefs = Prefs(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val info = serviceInfo
        if (info != null) {
            info.flags = info.flags or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            serviceInfo = info
        }
        if (prefs.hideNavigationEnabled) {
            setImmersiveMode(true)
        }
        registerVolumeObserver()
        mainHandler.postDelayed({ showTriggerBubble() }, 300L)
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
        AiRouterClient.onFallbackNoticeListener = { msg -> notifyFallbackBusy(msg) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!::prefs.isInitialized) prefs = Prefs(this)
        if (event.packageName?.toString() == packageName) return

        val eventType = event.eventType
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            hideHighlightBox()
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
        isServiceBound = false
        if (instance === this) instance = null
        mainHandler.removeCallbacksAndMessages(null)
        unregisterVolumeObserver()
        hideTriggerBubble()
        setImmersiveMode(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isServiceBound = false
        if (instance === this) instance = null
        try {
            unregisterReceiver(debugTriggerReceiver)
        } catch (_: Exception) {
        }
        unregisterVolumeObserver()
        hideTriggerBubble()
        stopGeneration()
        setImmersiveMode(false)
        mainHandler.removeCallbacksAndMessages(null)
        loopHttpClient.dispatcher.cancelAll()
        loopExecutor.shutdownNow()
        if (instance === this) {
            instance = null
        }
        AiRouterClient.onFallbackNoticeListener = null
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

    @Volatile
    var isWebSolveMode: Boolean = false

    private var attachedWebViewRef: WeakReference<WebView>? = null

    inner class AndroidBridge {
        @JavascriptInterface
        fun sendToAI(text: String) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            mainHandler.post {
                if (!isContinuousRunning || isPaused) return@post
                broadcastAutoSolveState("Web Solve -> Memproses AI...", null, true)
                solveLoopWithTextApi(clean)
            }
        }
    }

    fun attachInProcessWebView(webView: WebView) {
        attachedWebViewRef = WeakReference(webView)
        try {
            webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        } catch (_: Exception) {
        }
    }

    fun startWebSolveMode() {
        if (!::prefs.isInitialized) prefs = Prefs(this)
        isPaused = false
        isContinuousRunning = true
        isWebSolveMode = true
        isScanningOrAnswering = false
        updateTriggerBubbleUi(isRunning = true)
        broadcastAutoSolveState("Web Solve (DOM Injection)...", null, true)

        val root = rootInActiveWindow
        val webViewNode = findWebViewNode(root)
        val inProcessWebView = attachedWebViewRef?.get()
        if (webViewNode != null && inProcessWebView != null) {
            val extractJs = "(function(){let questionText=document.querySelector('.question-text')?.innerText||document.body.innerText;if(window.AndroidBridge){window.AndroidBridge.sendToAI(questionText);}})();"
            try {
                inProcessWebView.post {
                    inProcessWebView.evaluateJavascript(extractJs, null)
                }
                return
            } catch (_: Exception) {
            }
        }

        // Browser eksternal (Chrome/Brave) tidak mengizinkan cross-process WebView.evaluateJavascript
        isWebSolveMode = false
        Toast.makeText(this, "Gagal inject WebView, gunakan mode Vision Screenshot.", Toast.LENGTH_SHORT).show()
        startAutoSolveLoop()
    }

    private fun findWebViewNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || isOwnPackageBlocked(node)) return null
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("WebView", ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            val found = findWebViewNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private var highlightOverlayView: View? = null

    fun showHighlightBox(rect: Rect) {
        if (rect.width() <= 4 || rect.height() <= 4) return
        runOnMain {
            if (!isServiceBound) return@runOnMain
            hideHighlightBoxInternal()
            val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also {
                windowManager = it
            }
            val density = resources.displayMetrics.density
            val strokePx = (4 * density).toInt().coerceAtLeast(2)
            val radiusPx = 8f * density
            val box = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(Color.TRANSPARENT)
                    setStroke(strokePx, Color.parseColor("#00FF00"))
                    cornerRadius = radiusPx
                }
            }
            val params = WindowManager.LayoutParams(
                rect.width().coerceAtLeast(16),
                rect.height().coerceAtLeast(16),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = rect.left.coerceAtLeast(0)
                y = rect.top.coerceAtLeast(0)
            }
            try {
                wm.addView(box, params)
                highlightOverlayView = box
            } catch (_: Exception) {
                highlightOverlayView = null
            }
        }
    }

    fun hideHighlightBox() {
        runOnMain { hideHighlightBoxInternal() }
    }

    private fun hideHighlightBoxInternal() {
        val v = highlightOverlayView ?: return
        highlightOverlayView = null
        try {
            val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager)
            if (v.isAttachedToWindow || v.parent != null) {
                wm.removeView(v)
            }
        } catch (_: Exception) {
        }
    }

    private fun injectWebHighlightJs(index: Int): Boolean {
        val wv = attachedWebViewRef?.get() ?: return false
        val js = """
            (function(index) {
                document.querySelectorAll('.clestial-highlight').forEach(function(el) {
                    el.style.border = '';
                    el.style.boxShadow = '';
                    el.classList.remove('clestial-highlight');
                });
                var btn = document.querySelector('[data-cy="option-' + index + '"]') || document.querySelectorAll('[role="radio"], .option-container')[index];
                if (btn) {
                    btn.style.border = '4px solid #00FF00';
                    btn.style.borderRadius = '8px';
                    btn.style.boxShadow = '0px 0px 15px #00FF00';
                    btn.classList.add('clestial-highlight');
                }
            })($index);
        """.trimIndent()
        wv.post {
            try {
                wv.evaluateJavascript(js, null)
            } catch (_: Exception) {
            }
        }
        return true
    }

    private fun injectWebClickJs(index: Int, isComplex: Boolean): Boolean {
        val wv = attachedWebViewRef?.get() ?: return false
        val js = if (isComplex) {
            """
            (function(index){
                var el = document.querySelector('[data-cy="option-' + index + '"]') || document.querySelectorAll('[role="radio"], [role="checkbox"], .option-container')[index];
                if (!el) return;
                var r = el.getBoundingClientRect();
                var opts = {bubbles:true, cancelable:true, view:window, clientX:r.left+r.width/2, clientY:r.top+r.height/2};
                ['pointerdown','mousedown','pointerup','mouseup','click'].forEach(function(t){
                    el.dispatchEvent(t.startsWith('pointer') ? new PointerEvent(t, opts) : new MouseEvent(t, opts));
                });
            })($index);
            """.trimIndent()
        } else {
            """
            (function(index){
                var btn = document.querySelector('[data-cy="option-' + index + '"]');
                if (btn) {
                    btn.click();
                } else {
                    var options = document.querySelectorAll('[role="radio"], .option-container');
                    if (options[index]) options[index].click();
                }
            })($index);
            """.trimIndent()
        }
        wv.post {
            try {
                wv.evaluateJavascript(js, null)
            } catch (_: Exception) {
            }
        }
        return true
    }

    fun startAutoSolveLoop() {
        if (!::prefs.isInitialized) prefs = Prefs(this)
        isPaused = false
        isContinuousRunning = true
        isScanningOrAnswering = false
        pendingLoopRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLoopRunnable = null
        updateTriggerBubbleUi(isRunning = true)
        broadcastAutoSolveState(status = "Auto-Solving...", answerText = null, isRunning = true)
        runAutoSolveLoopStep()
    }

    fun stopAutoSolveLoop() {
        stopGeneration()
        updateTriggerBubbleUi(isRunning = false)
        broadcastAutoSolveState(status = "Dihentikan", answerText = null, isRunning = false)
    }

    fun stopGeneration() {
        isContinuousRunning = false
        isWebSolveMode = false
        isScanningOrAnswering = false
        hideHighlightBox()
        pendingClickRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClickRunnable = null
        pendingLoopRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLoopRunnable = null
        setTriggerBubbleSuppressedForIme(false)
    }

    private fun broadcastAutoSolveState(status: String, answerText: String?, isRunning: Boolean) {
        updateTriggerBubbleUi(isRunning)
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
        hideHighlightBox()
        val root = rootInActiveWindow
        val pinned = isScreenPinned()
        val nodes = if (root != null) collectNodesDeep(root) else emptyList()
        val screenText = nodes.joinToString("\n") { it.text }.trim()
        val (screenWidth, screenHeight) = getScreenDimensions()
        val hasImage = root != null && hasLargeImageView(root, screenWidth, screenHeight)
        val currentStem = extractQuestionStem(screenText)

        if (root != null &&
            findButtonByKeywords(nodes, listOf("selesai", "finish")) != null &&
            findButtonByKeywords(nodes, listOf("berikutnya", "next", "lanjut")) == null &&
            screenText.length < 60
        ) {
            isContinuousRunning = false
            broadcastAutoSolveState("Selesai!", null, false)
            return
        }

        // Pengaman Resume State berbasis teks (abaikan jika layar mengandung gambar besar atau teks sangat pendek)
        if (!hasImage &&
            currentStem.length >= 20 &&
            (currentStem == lastQuestionText || currentStem == lastQuestionStem)
        ) {
            Log.d("AutoScannerService", "Resume: Soal ini barusan dijawab ($currentStem). Langsung cari tombol Next.")
            mainHandler.postDelayed({ proceedToNextOrFinish() }, 400L)
            return
        }

        val isWayground = isWaygroundScreen(nodes)
        val shouldUseSilentVision = isWayground || pinned || hasImage || root == null || nodes.isEmpty() || screenText.length < 35
        if (shouldUseSilentVision) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val useLongScreen = needsLongScreenVisionCapture(root, nodes, pinned)
                Log.d(
                    "AutoScannerService",
                    "Silent Screenshot Vision (wayground=$isWayground, pinned=$pinned, hasImage=$hasImage, longScreen=$useLongScreen, rootNull=${root == null}, nodes=${nodes.size})"
                )
                if (isWayground) {
                    captureWaygroundWithZoomedImage { bmp, isStitched, errMsg ->
                        if (!isContinuousRunning || isPaused) {
                            if (bmp != null && !bmp.isRecycled) bmp.recycle()
                            return@captureWaygroundWithZoomedImage
                        }
                        if (bmp != null) {
                            solveLoopWithCloudflareVision(bmp, currentStem, true, isStitched)
                        } else {
                            stopLoopWithError(errMsg ?: "Gagal Silent Screenshot Wayground")
                        }
                    }
                } else if (useLongScreen) {
                    captureLongScreen { bmp, isStitched, errMsg ->
                        if (!isContinuousRunning || isPaused) {
                            if (bmp != null && !bmp.isRecycled) bmp.recycle()
                            return@captureLongScreen
                        }
                        if (bmp != null) {
                            solveLoopWithCloudflareVision(bmp, currentStem, hasImage, isStitched)
                        } else if (screenText.length >= 20) {
                            Log.i("AutoScannerService", "Long-Screen diblokir/gagal -> fallback ke Text API (len=${screenText.length})")
                            solveLoopWithTextApi(screenText)
                        } else {
                            stopLoopWithError(errMsg ?: "Gagal Silent Screenshot Long-Screen (kemungkinan diblokir FLAG_SECURE)")
                        }
                    }
                } else {
                    captureSoftScreenBitmap { bmp, errMsg ->
                        if (!isContinuousRunning || isPaused) {
                            if (bmp != null && !bmp.isRecycled) bmp.recycle()
                            return@captureSoftScreenBitmap
                        }
                        if (bmp != null) {
                            solveLoopWithCloudflareVision(bmp, currentStem, hasImage, isLongScreen = false)
                        } else if (screenText.length >= 20) {
                            Log.i("AutoScannerService", "Silent Screenshot diblokir/gagal -> fallback ke Text API (len=${screenText.length})")
                            solveLoopWithTextApi(screenText)
                        } else {
                            // DILARANG membuka Intent apapun (MediaProjection dihapus total); tampilkan error di panel keyboard
                            stopLoopWithError(errMsg ?: "Gagal Silent Screenshot (kemungkinan diblokir FLAG_SECURE)")
                        }
                    }
                }
                return
            }

            if (root == null || nodes.isEmpty() || screenText.length < 5) {
                stopLoopWithError("Silent Screenshot butuh Android 11+ (MediaProjection dihapus)")
                return
            }
        }

        if (root == null) {
            scheduleNextLoopStep(1500L)
            return
        }

        Log.d("AutoScannerService", "LoopStep (Text-Only) nodes=${nodes.size}, textLen=${screenText.length}")
        val initialParsed = extractQuestionAndOptions(nodes, screenText)
        if (needsFallbackScroll(nodes, initialParsed.first)) {
            val stitchedTexts = LinkedHashSet<String>()
            nodes.forEach { stitchedTexts.add(it.text) }
            performFallbackScrollAndStitch(
                stitchedTexts = stitchedTexts,
                scrollHistory = ArrayList(),
                step = 0
            ) { finalText, scrollHistory ->
                restoreScrollPosition(scrollHistory) {
                    if (!isContinuousRunning || isPaused) return@restoreScrollPosition
                    solveLoopWithTextApi(finalText)
                }
            }
        } else {
            solveLoopWithTextApi(screenText)
        }
    }

    private fun stopLoopWithError(statusMessage: String) {
        Log.e("AutoScannerService", "Auto-Solve dihentikan karena error: $statusMessage")
        stopGeneration()
        emitStatus(statusMessage)
        broadcastAutoSolveState(statusMessage, statusMessage, false)
        mainHandler.post {
            try {
                Toast.makeText(this, statusMessage, Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun notifyFallbackBusy(msg: String) {
        mainHandler.post {
            broadcastAutoSolveState(msg, null, isContinuousRunning)
            try {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun enqueuePostWithFallbackRetry(
        url: String,
        authToken: String,
        payloadJson: String,
        label: String,
        allowModelFallback: Boolean = true,
        onSuccessBody: (String) -> Unit
    ) {
        val reqBuilder = Request.Builder()
            .url(url)
            .post(payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json")
        if (authToken.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $authToken")
        }

        loopHttpClient.newCall(reqBuilder.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e("AutoSolveLoop", "$label gagal", e)
                mainHandler.post {
                    if (!isContinuousRunning || isPaused) return@post
                    stopLoopWithError("Gagal koneksi $label: ${e.message ?: "Timeout"}")
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val body = response.use { it.body?.string().orEmpty() }
                val ok = response.isSuccessful

                mainHandler.post {
                    if (!isContinuousRunning || isPaused) return@post
                    if (!ok || body.isBlank()) {
                        val errMsg = try {
                            JSONObject(body).optString("error", "HTTP $code")
                        } catch (_: Exception) {
                            "HTTP $code"
                        }
                        stopLoopWithError("Error $label ($errMsg)")
                        return@post
                    }
                    onSuccessBody(body)
                }
            }
        })
    }

    private fun needsLongScreenVisionCapture(
        root: AccessibilityNodeInfo?,
        nodes: List<ScannedNode>,
        pinned: Boolean
    ): Boolean {
        if (pinned || root == null) return true
        if (findScrollableNode(root, forward = true) != null) return true
        if (nodes.any { it.text.endsWith("...") || it.text.endsWith("…") }) return true
        if (nodes.isNotEmpty() &&
            findButtonByKeywords(nodes, listOf("next", "berikutnya", "lanjut", "kumpulkan", "selesai", "finish")) == null
        ) {
            return true
        }
        return false
    }

    private fun captureWaygroundWithZoomedImage(onResult: (Bitmap?, Boolean, String?) -> Unit) {
        broadcastAutoSolveState("Wayground: Scan soal & zoom gambar...", null, true)
        captureSoftScreenBitmap { bmpMain, errMain ->
            if (!isContinuousRunning || isPaused || bmpMain == null) {
                if (bmpMain != null && !bmpMain.isRecycled) bmpMain.recycle()
                onResult(null, false, errMain)
                return@captureSoftScreenBitmap
            }
            val (sw, sh) = getScreenDimensions()
            dispatchBlindTap(sw * 0.12f, sh * 0.34f) { tapped ->
                if (!tapped || !isContinuousRunning || isPaused) {
                    onResult(bmpMain, false, null)
                    return@dispatchBlindTap
                }
                mainHandler.postDelayed({
                    if (!isContinuousRunning || isPaused) {
                        if (!bmpMain.isRecycled) bmpMain.recycle()
                        return@postDelayed
                    }
                    captureSoftScreenBitmap { bmpZoom, _ ->
                        dispatchBlindTap(sw * 0.90f, sh * 0.16f) {
                            mainHandler.postDelayed({
                                if (!isContinuousRunning || isPaused) {
                                    if (!bmpMain.isRecycled) bmpMain.recycle()
                                    if (bmpZoom != null && !bmpZoom.isRecycled) bmpZoom.recycle()
                                    return@postDelayed
                                }
                                if (bmpZoom != null && !areBitmapsSimilar(bmpMain, bmpZoom)) {
                                    if (!bmpMain.isRecycled) bmpMain.recycle()
                                    onResult(bmpZoom, false, null)
                                } else {
                                    if (bmpZoom != null && !bmpZoom.isRecycled) bmpZoom.recycle()
                                    onResult(bmpMain, false, null)
                                }
                            }, 450L)
                        }
                    }
                }, 650L)
            }
        }
    }

    private fun captureLongScreen(onResult: (Bitmap?, Boolean, String?) -> Unit) {
        broadcastAutoSolveState("Silent Screenshot (Atas)...", null, true)
        captureSoftScreenBitmap { bitmapTop, errTop ->
            if (!isContinuousRunning || isPaused || bitmapTop == null) {
                if (bitmapTop != null && !bitmapTop.isRecycled) bitmapTop.recycle()
                onResult(null, false, errTop)
                return@captureSoftScreenBitmap
            }

            val root = rootInActiveWindow
            val scrollForward: (Boolean, Boolean) -> Unit = { ok, usedNodeAction ->
                if (!ok || !isContinuousRunning || isPaused) {
                    onResult(bitmapTop, false, null)
                } else {
                    broadcastAutoSolveState("Auto-Scroll ke bawah...", null, true)
                    mainHandler.postDelayed({
                        if (!isContinuousRunning || isPaused) {
                            if (!bitmapTop.isRecycled) bitmapTop.recycle()
                            return@postDelayed
                        }
                        captureSoftScreenBitmap { bitmapBottom, _ ->
                            val history = listOf(ScrollStepRecord(usedNodeAction))
                            restoreScrollPosition(history) {
                                if (!isContinuousRunning || isPaused) {
                                    if (!bitmapTop.isRecycled) bitmapTop.recycle()
                                    if (bitmapBottom != null && !bitmapBottom.isRecycled) bitmapBottom.recycle()
                                    return@restoreScrollPosition
                                }
                                if (bitmapBottom == null) {
                                    onResult(bitmapTop, false, null)
                                    return@restoreScrollPosition
                                }
                                loopExecutor.execute {
                                    val stitched = try {
                                        if (areBitmapsSimilar(bitmapTop, bitmapBottom)) {
                                            bitmapBottom.recycle()
                                            null
                                        } else {
                                            stitchBitmapsVertically(bitmapTop, bitmapBottom)
                                        }
                                    } catch (_: Exception) {
                                        if (!bitmapBottom.isRecycled) bitmapBottom.recycle()
                                        null
                                    }
                                    mainHandler.post {
                                        if (stitched != null) {
                                            if (!bitmapTop.isRecycled) bitmapTop.recycle()
                                            if (!bitmapBottom.isRecycled) bitmapBottom.recycle()
                                            onResult(stitched, true, null)
                                        } else {
                                            onResult(bitmapTop, false, null)
                                        }
                                    }
                                }
                            }
                        }
                    }, LONG_SCREEN_RENDER_DELAY_MS)
                }
            }

            if (root != null) {
                scrollForwardOnce(root) { ok, usedNodeAction ->
                    scrollForward(ok, usedNodeAction)
                }
            } else {
                dispatchVerticalSwipe(startYRatio = 0.80f, endYRatio = 0.20f) { ok ->
                    scrollForward(ok, false)
                }
            }
        }
    }

    private fun stitchBitmapsVertically(top: Bitmap, bottom: Bitmap): Bitmap {
        val width = maxOf(top.width, bottom.width)
        val height = top.height + bottom.height
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawBitmap(top, 0f, 0f, null)
        canvas.drawBitmap(bottom, 0f, top.height.toFloat(), null)
        return result
    }

    private fun areBitmapsSimilar(a: Bitmap, b: Bitmap): Boolean {
        if (a.width != b.width || a.height != b.height || a.width <= 0 || a.height <= 0) return false
        val yStart = (a.height * 0.22f).toInt()
        val yEnd = (a.height * 0.78f).toInt()
        val stepX = maxOf(1, a.width / 12)
        val stepY = maxOf(1, (yEnd - yStart) / 16)
        var total = 0
        var diff = 0
        var y = yStart
        while (y < yEnd) {
            var x = stepX / 2
            while (x < a.width) {
                val p1 = a.getPixel(x, y)
                val p2 = b.getPixel(x, y)
                val delta = kotlin.math.abs(Color.red(p1) - Color.red(p2)) +
                    kotlin.math.abs(Color.green(p1) - Color.green(p2)) +
                    kotlin.math.abs(Color.blue(p1) - Color.blue(p2))
                if (delta > 30) diff++
                total++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && diff * 100 / total < 4
    }

    private fun solveLoopWithCloudflareVision(
        bitmap: Bitmap,
        currentStem: String,
        hasImage: Boolean,
        isLongScreen: Boolean = false
    ) {
        if (!isContinuousRunning || isPaused) {
            if (!bitmap.isRecycled) bitmap.recycle()
            return
        }
        val statusLabel = if (isLongScreen) {
            "Long-Screen Gabung -> Cloudflare Vision..."
        } else {
            "Silent Screenshot -> Cloudflare Vision..."
        }
        broadcastAutoSolveState(statusLabel, null, true)
        loopExecutor.execute {
            val b64 = try {
                ScreenOcrProcessor.bitmapToBase64Jpeg(
                    bitmap,
                    quality = 75,
                    maxSide = if (isLongScreen) 2400 else 1440
                )
            } catch (_: Exception) {
                ""
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }

            if (b64.isBlank()) {
                mainHandler.post {
                    if (isContinuousRunning && !isPaused) {
                        stopLoopWithError("Gagal mengonversi Silent Screenshot ke Base64 JPEG 60%")
                    }
                }
                return@execute
            }

            val waygroundRule = "Khusus Wayground (tombol A/B/C/D diacak urutannya): WAJIB lakukan 2 langkah: (1) Hitung & tentukan huruf jawaban yang benar (A/B/C/D), (2) Baca huruf yang tertulis di 4 bar warna (1=Hijau paling atas, 2=Ungu, 3=Oranye, 4=Toska paling bawah), lalu cocokkan huruf jawaban dengan nomor bar-nya. Format [KUNCI] WAJIB: [KUNCI] <HURUF> POSISI:<1-4> | <penjelasan>."
            val visionPrompt = if (isLongScreen) {
                "${AiRouterClient.LONG_SCREEN_VISION_SCAN_PROMPT}\nJika ada kotak jawaban esai/isian atau soal uraian, WAJIB sertakan langkah/cara pengerjaan lengkap.\n$waygroundRule\n$EXAM_FORMAT_RULES"
            } else {
                "Baca seluruh soal dari gambar layar ujian ini (abaikan tombol navigasi bawah). Jika ada kotak jawaban esai/isian atau soal uraian, WAJIB sertakan langkah/cara pengerjaan lengkap.\n$waygroundRule\n$EXAM_FORMAT_RULES"
            }
            val comboModel = AiRouterClient.resolveComboModel(prefs.chatGptModel)
            val payload = AiRouterClient.buildGeminiScanPayload(b64, visionPrompt, comboModel)
            val jwt = prefs.licenseJwtToken.trim()

            enqueuePostWithFallbackRetry(
                url = GEMINI_SCAN_URL,
                authToken = jwt,
                payloadJson = payload,
                label = "Cloudflare Vision"
            ) { body ->
                val extracted = try {
                    val t = body.trim()
                    if (t.startsWith("{")) JSONObject(t).optString("text", "").trim() else t
                } catch (_: Exception) {
                    body.trim()
                }
                if (extracted.isBlank()) {
                    stopLoopWithError("Respons Cloudflare Vision kosong")
                } else {
                    if (!hasImage && currentStem.length >= 20) {
                        lastQuestionText = currentStem
                        lastQuestionStem = currentStem
                    }
                    handleLoopAiReply(
                        formattedReply = AiRouterClient.formatGeminiScanOutput(extracted),
                        isPinVisionFallback = true
                    )
                }
            }
        }
    }

    private fun solveLoopWithTextApi(screenText: String) {
        if (!isContinuousRunning || isPaused) return
        val cleanText = screenText.trim()
        if (cleanText.length < 5) {
            stopLoopWithError("Teks soal tidak terbaca di layar")
            return
        }
        val currentStem = extractQuestionStem(cleanText)
        val jwt = prefs.licenseJwtToken.trim()
        val prompt = "Baca soal ujian ini dan jawab.\n$EXAM_FORMAT_RULES"
        val payload = JSONObject().apply {
            put("text", cleanText.take(2500))
            put("prompt", prompt)
        }.toString()

        broadcastAutoSolveState("Gemini API (Teks)...", null, true)
        enqueuePostWithFallbackRetry(
            url = GEMINI_SCAN_URL,
            authToken = jwt,
            payloadJson = payload,
            label = "Gemini API"
        ) { body ->
            val extracted = try {
                val t = body.trim()
                if (t.startsWith("{")) JSONObject(t).optString("text", "").trim() else t
            } catch (_: Exception) {
                body.trim()
            }
            if (extracted.isBlank()) {
                stopLoopWithError("Respons Gemini API kosong")
            } else {
                if (currentStem.length >= 20) {
                    lastQuestionText = currentStem
                    lastQuestionStem = currentStem
                }
                handleLoopAiReply(AiRouterClient.formatGeminiScanOutput(extracted))
            }
        }
    }

    private fun handleLoopAiReply(
        formattedReply: String,
        isPinVisionFallback: Boolean = false
    ) {
        if (!isContinuousRunning) return
        Log.i("AutoScannerService", "AI Reply (pinVision=$isPinVisionFallback): ${formattedReply.take(120)}")
        broadcastAutoSolveState("Auto-Solving...", formattedReply, true)

        val parsed = AiRouterClient.parseAutoSolveReply(formattedReply)
        val root = rootInActiveWindow
        val nodes = if (root != null) collectNodesDeep(root) else emptyList()
        Log.i("AutoScannerService", "Parsed TIPE=${parsed.type}, letters=${parsed.letters}, tf=${parsed.trueFalseItems}, nodes=${nodes.size}")
        val fallbackEssay = parsed.essayText
            .ifBlank { parsed.keyRaw }
            .ifBlank { formattedReply }
            .replace(Regex("""(?i)\[TIPE\s*:[^\]]*\]\s*"""), "")
            .replace(Regex("""(?i)\[KUNCI\]\s*"""), "")
            .trim()

        // Jika AccessibilityNodeInfo null/kosong (misal Mode Semat), langsung tembak buta tengah layar (50%, 50%) lalu paste/ketik
        if (root == null || nodes.isEmpty()) {
            if (fallbackEssay.isNotEmpty()) {
                Log.d("AutoScannerService", "AccessibilityNodeInfo kosong -> Blind Tap Esai (50%, 50%) & Paste")
                fillEditableNodeSafely(null, fallbackEssay) {
                    mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                }
            } else {
                abortLoopOnMissingAnswer("Jawaban kosong dari Gemini Vision", formattedReply)
            }
            return
        }

        when (parsed.type) {
            AiRouterClient.ExamQuestionType.ISIAN -> {
                if (isWaygroundScreen(nodes)) {
                    val letter = parsed.letters.firstOrNull()
                        ?: Regex("""\b([A-D])\b""", RegexOption.IGNORE_CASE).find(formattedReply)?.groupValues?.getOrNull(1)?.uppercase()?.firstOrNull()
                    if (letter != null) {
                        verifyWaygroundBarAndTap(letter, formattedReply)
                    } else {
                        abortLoopOnMissingAnswer("Wayground: opsi PG tidak ditemukan", formattedReply)
                    }
                    return
                }
                val editableNode = findEditableNode(root)
                // Baik editableNode ditemukan atau tidak (mis. WebView/Pin Mode), tap tengah kotak / tengah layar (50%, 50%) -> tunggu 800ms -> paste
                fillEditableNodeSafely(editableNode, fallbackEssay) {
                    mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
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
                if (isWebSolveMode && letters.isNotEmpty() && attachedWebViewRef?.get() != null) {
                    var injectedAny = false
                    letters.forEach { ch ->
                        val idx = (ch.uppercaseChar() - 'A').coerceIn(0, 4)
                        if (injectWebClickJs(idx, isComplex = true)) injectedAny = true
                    }
                    if (injectedAny) {
                        mainHandler.postDelayed({ proceedToNextOrFinish() }, 600L)
                        return
                    }
                }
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
                val singleLetter = parsed.letters.firstOrNull()
                if (isWebSolveMode && singleLetter != null) {
                    val idx = (singleLetter.uppercaseChar() - 'A').coerceIn(0, 4)
                    if (injectWebHighlightJs(idx)) {
                        if (prefs.showHighlightEnabled) {
                            isContinuousRunning = false
                            broadcastAutoSolveState("Kotak Hijau ditandai — klik manual", formattedReply, false)
                            return
                        }
                        mainHandler.postDelayed({
                            if (!isContinuousRunning || isPaused) return@postDelayed
                            if (injectWebClickJs(idx, isComplex = false)) {
                                mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                            }
                        }, 500L)
                        return
                    }
                }
                val targetNode = if (isWaygroundScreen(nodes)) {
                    null
                } else {
                    findMatchingTargetNodeWithFallback(root, nodes, singleLetter, parsed.keyRaw)
                }
                if (targetNode != null) {
                    val rect = Rect()
                    targetNode.getBoundsInScreen(rect)
                    showHighlightBox(rect)
                    if (prefs.showHighlightEnabled) {
                        isContinuousRunning = false
                        broadcastAutoSolveState("Kotak Hijau ditandai — klik manual", formattedReply, false)
                        return
                    }
                    mainHandler.postDelayed({
                        if (!isContinuousRunning || isPaused) return@postDelayed
                        clickChoiceNodeDirectOrGesture(targetNode) { clicked ->
                            hideHighlightBox()
                            if (clicked) {
                                mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                            } else {
                                abortLoopOnMissingAnswer("Jawaban tidak ditemukan di layar", formattedReply)
                            }
                        }
                    }, 500L)
                } else if (isWaygroundScreen(nodes) && singleLetter != null) {
                    verifyWaygroundBarAndTap(singleLetter, formattedReply)
                } else if (editableNode != null && fallbackEssay.isNotEmpty()) {
                    fillEditableNodeSafely(editableNode, fallbackEssay) {
                        mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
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

    private enum class NavActionResult {
        NEXT_CLICKED,
        SUBMIT_CLICKED,
        FAILED
    }

    private fun findWaygroundBarCenterYByColor(bmp: Bitmap, colorKeyword: String): Float? {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return null
        val x = w / 2
        val yStart = (h * 0.25f).toInt().coerceIn(0, h - 1)
        val yEnd = (h * 0.90f).toInt().coerceIn(yStart, h - 1)

        fun matches(pixel: Int): Boolean {
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            return when {
                colorKeyword.contains("HIJAU") -> g > 130 && r in 100..210 && b < 90
                colorKeyword.contains("UNGU") -> b > 170 && r in 90..200 && g < 140
                colorKeyword.contains("ORANYE") -> r > 200 && g in 60..165 && b < 80
                colorKeyword.contains("TOSKA") -> g > 140 && b > 130 && r < 95
                else -> false
            }
        }

        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (y in yStart..yEnd) {
            if (matches(bmp.getPixel(x, y))) {
                if (curStart == -1) curStart = y
                curLen++
                if (curLen > bestLen) {
                    bestLen = curLen
                    bestStart = curStart
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        return if (bestStart >= 0 && bestLen >= (h * 0.03f).toInt()) {
            (bestStart + bestLen / 2f)
        } else {
            null
        }
    }

    private fun verifyWaygroundBarAndTap(singleLetter: Char, formattedReply: String) {
        val targetLetter = singleLetter.uppercaseChar()
        val tapAtY: (Float, String) -> Unit = { tapY, label ->
            val (sw, sh) = getScreenDimensions()
            val tapX = sw * 0.50f
            val clampedY = tapY.coerceIn(1f, (sh - 1).coerceAtLeast(1).toFloat())
            val barHalfH = (sh * 0.036f).toInt().coerceAtLeast(36)
            val barMarginX = (sw * 0.04f).toInt().coerceAtLeast(16)
            val barRect = Rect(
                barMarginX,
                (clampedY - barHalfH).toInt().coerceAtLeast(0),
                (sw - barMarginX).coerceAtLeast(barMarginX + 20),
                (clampedY + barHalfH).toInt().coerceAtMost(sh)
            )
            showHighlightBox(barRect)
            if (prefs.showHighlightEnabled) {
                isContinuousRunning = false
                broadcastAutoSolveState("Kotak Hijau ditandai — klik manual", formattedReply, false)
            } else {
                mainHandler.postDelayed({
                    if (!isContinuousRunning || isPaused) return@postDelayed
                    Log.i("AutoScannerService", "Wayground verified tap opsi $targetLetter ($label) di ($tapX, $clampedY)")
                    dispatchBlindTap(tapX, clampedY) { clicked ->
                        hideHighlightBox()
                        if (clicked) {
                            mainHandler.postDelayed({ proceedToNextOrFinish() }, 500L)
                        } else {
                            abortLoopOnMissingAnswer("Gagal tap opsi Wayground", formattedReply)
                        }
                    }
                }, 500L)
            }
        }
        val tapBarByPos: (Int) -> Unit = { pos1Based ->
            val idx = (pos1Based - 1).coerceIn(0, 3)
            val yRatios = floatArrayOf(0.575f, 0.660f, 0.745f, 0.820f)
            val (_, sh) = getScreenDimensions()
            tapAtY(sh * yRatios[idx], "pos=${idx + 1}")
        }
        val fallbackPos = Regex("""(?i)POSISI\s*[:=]?\s*([1-4])""").find(formattedReply)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: ((targetLetter - 'A') + 1).coerceIn(1, 4)

        val root = rootInActiveWindow
        val afterScrollReady: () -> Unit = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                captureSoftScreenBitmap { bmpCheck, _ ->
                    if (!isContinuousRunning || isPaused) {
                        if (bmpCheck != null && !bmpCheck.isRecycled) bmpCheck.recycle()
                        return@captureSoftScreenBitmap
                    }
                    if (bmpCheck == null) {
                        tapBarByPos(fallbackPos)
                        return@captureSoftScreenBitmap
                    }
                    loopExecutor.execute {
                        val b64 = try {
                            ScreenOcrProcessor.bitmapToBase64Jpeg(bmpCheck, quality = 65, maxSide = 1280)
                        } catch (_: Exception) {
                            ""
                        }
                        if (b64.isBlank()) {
                            if (!bmpCheck.isRecycled) bmpCheck.recycle()
                            mainHandler.post { tapBarByPos(fallbackPos) }
                            return@execute
                        }
                        val locatePrompt = "Lihat 4 bar warna pilihan jawaban di layar ini (HIJAU, UNGU, ORANYE, TOSKA). Tombol yang bertuliskan huruf '$targetLetter' ada di warna apa dan urutan ke berapa dari atas (1-4)? Jawab singkat format: WARNA:<HIJAU/UNGU/ORANYE/TOSKA> POSISI:<1-4>"
                        val payload = AiRouterClient.buildGeminiScanPayload(b64, locatePrompt, AiRouterClient.resolveComboModel(prefs.chatGptModel))
                        enqueuePostWithFallbackRetry(
                            url = GEMINI_SCAN_URL,
                            authToken = prefs.licenseJwtToken.trim(),
                            payloadJson = payload,
                            label = "Wayground Bar Locate"
                        ) { body ->
                            val text = try {
                                val t = body.trim()
                                if (t.startsWith("{")) JSONObject(t).optString("text", "").trim() else t
                            } catch (_: Exception) {
                                body.trim()
                            }
                            val upper = text.uppercase(Locale.ROOT)
                            val colorKey = listOf("HIJAU", "UNGU", "ORANYE", "TOSKA").firstOrNull { upper.contains(it) }
                            val exactY = if (colorKey != null && !bmpCheck.isRecycled) {
                                findWaygroundBarCenterYByColor(bmpCheck, colorKey)
                            } else {
                                null
                            }
                            if (!bmpCheck.isRecycled) bmpCheck.recycle()
                            Log.i("AutoScannerService", "Wayground Bar Locate: letter=$targetLetter -> reply='$text' -> color=$colorKey exactY=$exactY")
                            if (exactY != null) {
                                tapAtY(exactY, "color=$colorKey")
                            } else {
                                val pos = Regex("""([1-4])""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: fallbackPos
                                tapBarByPos(pos)
                            }
                        }
                    }
                }
            } else {
                tapBarByPos(fallbackPos)
            }
        }

        if (root != null) {
            scrollForwardOnce(root) { _, _ ->
                mainHandler.postDelayed({ afterScrollReady() }, 400L)
            }
        } else {
            afterScrollReady()
        }
    }

    private fun isWaygroundScreen(nodes: List<ScannedNode>): Boolean {
        return nodes.any {
            it.text.contains("wayground.com", ignoreCase = true)
        }
    }

    private fun proceedToNextOrFinish() {
        if (!isContinuousRunning || isPaused) return
        val root = rootInActiveWindow
        val nodes = if (root != null) collectNodesDeep(root) else emptyList()
        if (isWaygroundScreen(nodes)) {
            if (isLastQuestionScreen(nodes)) {
                isContinuousRunning = false
                broadcastAutoSolveState("Selesai! (Wayground)", null, false)
                return
            }
            val delayMs = resolveClickDelayMs().coerceAtLeast(3500L)
            Log.i("AutoScannerService", "Wayground: auto-advance tanpa klik Next, jeda ${delayMs}ms")
            broadcastAutoSolveState("Wayground: lanjut soal berikutnya...", null, true)
            scheduleNextLoopStep(delayMs)
            return
        }
        clickNextButton(root) { outcome ->
            if (!isContinuousRunning || isPaused) return@clickNextButton
            when (outcome) {
                NavActionResult.NEXT_CLICKED -> {
                    val delayMs = resolveClickDelayMs().coerceAtLeast(600L)
                    Log.i("AutoScannerService", "proceedToNextOrFinish: jeda ${delayMs}ms sebelum soal berikutnya")
                    if (delayMs >= 3000L) {
                        broadcastAutoSolveState("Jeda ${formatDelay(delayMs)} sebelum soal berikutnya...", null, true)
                    }
                    scheduleNextLoopStep(delayMs)
                }
                NavActionResult.SUBMIT_CLICKED -> {
                    isContinuousRunning = false
                    broadcastAutoSolveState("Selesai! Cek ulang sebelum Kumpulkan.", null, false)
                }
                NavActionResult.FAILED -> {
                    isContinuousRunning = false
                    broadcastAutoSolveState("Selesai!", null, false)
                }
            }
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

    private fun nodeMatchesEssayPlaceholder(node: AccessibilityNodeInfo): Boolean {
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString().orEmpty()
        } else {
            ""
        }
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        return hint.contains("masukkan jawaban", ignoreCase = true) ||
            text.contains("masukkan jawaban anda di sini", ignoreCase = true) ||
            desc.contains("masukkan jawaban", ignoreCase = true)
    }

    private fun findEditableNode(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        val editWithHint = findEditableCandidate(root, requireEditable = true, requirePlaceholderHint = true)
        if (editWithHint != null) return editWithHint
        val anyEditable = findEditableCandidate(root, requireEditable = true, requirePlaceholderHint = false)
        if (anyEditable != null) return anyEditable
        return findEditableCandidate(root, requireEditable = false, requirePlaceholderHint = true)
    }

    private fun findEditableCandidate(
        node: AccessibilityNodeInfo?,
        requireEditable: Boolean,
        requirePlaceholderHint: Boolean
    ): AccessibilityNodeInfo? {
        if (node == null || isOwnPackageBlocked(node)) return null
        val cls = node.className?.toString().orEmpty()
        val isEdit = node.isEditable || cls.contains("EditText", ignoreCase = true)
        val hasHint = nodeMatchesEssayPlaceholder(node)
        if ((!requireEditable || isEdit) && (!requirePlaceholderHint || hasHint)) {
            if (isEdit || hasHint) {
                val resId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                val isBrowserUrlBar = resId.contains("url_bar") ||
                    resId.contains("omnibox") ||
                    resId.contains("location_bar") ||
                    resId.contains("search_box")
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val (_, sh) = getScreenDimensions()
                val isTopAddressBar = sh > 0 && rect.top < (sh * 0.16f) && rect.height() < (sh * 0.12f)
                if (!isBrowserUrlBar && !isTopAddressBar && rect.width() > 24 && rect.height() > 16) {
                    return node
                }
            }
        }
        for (i in 0 until node.childCount) {
            val found = findEditableCandidate(node.getChild(i), requireEditable, requirePlaceholderHint)
            if (found != null) return found
        }
        return null
    }

    private fun forceShowImeForEditableField() {
        try {
            setTriggerBubbleSuppressedForIme(true)
            ClestialIME.instance?.forceShowKeyboard()

            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val imeView = ClestialIME.instance?.window?.window?.decorView ?: immersiveOverlayView
            if (imeView != null) {
                imm.showSoftInput(imeView, InputMethodManager.SHOW_FORCED)
            }
            if (ClestialIME.instance == null) {
                @Suppress("DEPRECATION")
                imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
            }
        } catch (e: Exception) {
            Log.w("AutoScannerService", "Gagal memaksa keyboard muncul untuk kolom isian", e)
        }
    }

    private fun copyAnswerToClipboard(cleanText: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Jawaban Uraian", cleanText))
        } catch (_: Exception) {
        }
    }

    private fun performSetTextOrPaste(node: AccessibilityNodeInfo?, cleanText: String) {
        // 1. Selalu siapkan Clipboard terlebih dahulu agar paste murni siap dipakai WebView
        copyAnswerToClipboard(cleanText)

        val activeNode = node ?: try {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Exception) {
            null
        }

        if (activeNode != null) {
            try {
                activeNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            } catch (_: Exception) {
            }
            // 2. Prioritaskan paste murni via Accessibility ACTION_PASTE
            val pasteOk = try {
                activeNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {
                false
            }
            val populatedAfterPaste = if (pasteOk) {
                try {
                    activeNode.refresh()
                    val t = activeNode.text?.toString()?.trim().orEmpty()
                    t.isNotEmpty() && !t.contains("masukkan jawaban", ignoreCase = true)
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
            if (populatedAfterPaste) {
                Log.i("AutoScannerService", "ISIAN: ACTION_PASTE berhasil (len=${cleanText.length})")
                return
            }
        }

        // 3. Fallback paste murni lewat ClestialIME (performContextMenuAction android.R.id.paste -> commitText)
        val imePasted = ClestialIME.instance?.pasteFromClipboard(cleanText) == true
        Log.i("AutoScannerService", "ISIAN: pasteFromClipboard=$imePasted (len=${cleanText.length})")
        if (!imePasted && activeNode != null) {
            try {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cleanText)
                }
                val setOk = activeNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                Log.i("AutoScannerService", "ISIAN: ACTION_SET_TEXT=$setOk (len=${cleanText.length})")
            } catch (_: Exception) {
            }
        }
    }

    private fun fillEditableNodeSafely(
        node: AccessibilityNodeInfo?,
        answerText: String,
        onComplete: () -> Unit
    ) {
        val clean = answerText.trim()
        if (clean.isEmpty()) {
            onComplete()
            return
        }

        // Sembunyikan Trigger Bubble sementara agar tidak menghalangi fokus window sistem saat keyboard naik
        setTriggerBubbleSuppressedForIme(true)

        val scheduleFocusAndFill: () -> Unit = {
            if (!isContinuousRunning || isPaused) {
                setTriggerBubbleSuppressedForIme(false)
            } else {
                // Paksa keyboard IME muncul sebelum jeda kursor + pengisian teks
                forceShowImeForEditableField()
                pendingClickRunnable?.let { mainHandler.removeCallbacks(it) }
                val focusAndPasteRunnable = Runnable {
                    pendingClickRunnable = null
                    if (!isContinuousRunning || isPaused) {
                        setTriggerBubbleSuppressedForIme(false)
                        return@Runnable
                    }
                    val targetNode = try {
                        if (node != null && node.refresh()) {
                            node
                        } else {
                            rootInActiveWindow?.let { findEditableNode(it) } ?: node
                        }
                    } catch (_: Exception) {
                        node
                    }
                    performSetTextOrPaste(targetNode, clean)
                    mainHandler.postDelayed({
                        if (isImeWindowVisible()) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                            mainHandler.postDelayed({
                                setTriggerBubbleSuppressedForIme(false)
                                onComplete()
                            }, 350L)
                        } else {
                            setTriggerBubbleSuppressedForIme(false)
                            onComplete()
                        }
                    }, 220L)
                }
                pendingClickRunnable = focusAndPasteRunnable
                // Tunggu 800ms agar kursor aktif/berkedip dan WebView siap menerima ACTION_FOCUS & paste
                mainHandler.postDelayed(focusAndPasteRunnable, EDIT_TEXT_FOCUS_DELAY_MS)
            }
        }

        val (screenWidth, screenHeight) = getScreenDimensions()
        val rect = if (node != null) resolveTapBounds(node) else null
        val tapX: Float
        val tapY: Float
        if (rect != null) {
            tapX = rect.centerX().toFloat().coerceIn(1f, (screenWidth - 1).coerceAtLeast(1).toFloat())
            tapY = rect.centerY().toFloat().coerceIn(1f, (screenHeight - 1).coerceAtLeast(1).toFloat())
        } else {
            // Tembak buta tepat di tengah layar (X=50%, Y=50%) jika node EditText / AccessibilityNodeInfo kosong
            tapX = (screenWidth * 0.50f).coerceIn(1f, (screenWidth - 1).coerceAtLeast(1).toFloat())
            tapY = (screenHeight * 0.50f).coerceIn(1f, (screenHeight - 1).coerceAtLeast(1).toFloat())
        }
        dispatchTapGesture(tapX, tapY, 60L) {
            scheduleFocusAndFill()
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

    private fun findBottomSubmitKumpulkanNode(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val nodes = collectNodesDeep(root)
        val keywords = listOf("kumpulkan", "selesai", "finish", "submit")
        val centerMinX = screenWidth * 0.25f
        val centerMaxX = screenWidth * 0.75f

        val strictBottom = nodes.firstOrNull { sn ->
            val lower = sn.text.trim().lowercase(Locale.ROOT)
            val cx = sn.bounds.centerX().toFloat()
            val cy = sn.bounds.centerY().toFloat()
            sn.visible &&
                cy > screenHeight * 0.85f &&
                cx in centerMinX..centerMaxX &&
                keywords.any { kw -> lower == kw || lower.contains(kw) }
        }
        if (strictBottom != null) return strictBottom.node

        // Pada rasio layar 20:9 tombol biru penuh "Kumpulkan" berada tepat di atas bar navigasi (Y ~ 80%-86%)
        return nodes.firstOrNull { sn ->
            val lower = sn.text.trim().lowercase(Locale.ROOT)
            val cx = sn.bounds.centerX().toFloat()
            val cy = sn.bounds.centerY().toFloat()
            sn.visible &&
                cy > screenHeight * 0.78f &&
                cx in centerMinX..centerMaxX &&
                (lower == "kumpulkan" || lower.contains("kumpulkan"))
        }?.node
    }

    private fun isLastQuestionScreen(nodes: List<ScannedNode>): Boolean {
        val regex = Regex("""no\.?\s*(\d+)\s*/\s*(\d+)""", RegexOption.IGNORE_CASE)
        for (sn in nodes) {
            val match = regex.find(sn.text) ?: continue
            val cur = match.groupValues[1].toIntOrNull() ?: continue
            val total = match.groupValues[2].toIntOrNull() ?: continue
            if (total > 0 && cur == total) return true
        }
        return false
    }

    private fun isImeWindowVisible(): Boolean {
        return try {
            windows?.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        } catch (_: Exception) {
            false
        }
    }

    private fun clickNextButton(
        root: AccessibilityNodeInfo?,
        onOutcome: (NavActionResult) -> Unit
    ) {
        if (isImeWindowVisible()) {
            Log.i("AutoScannerService", "clickNextButton: IME masih terbuka -> tutup keyboard dulu sebelum klik Next")
            performGlobalAction(GLOBAL_ACTION_BACK)
            mainHandler.postDelayed({
                if (!isContinuousRunning || isPaused) return@postDelayed
                clickNextButtonInternal(rootInActiveWindow, onOutcome)
            }, 380L)
            return
        }
        clickNextButtonInternal(root, onOutcome)
    }

    private fun clickNextButtonInternal(
        root: AccessibilityNodeInfo?,
        onOutcome: (NavActionResult) -> Unit
    ) {
        val (screenWidth, screenHeight) = getScreenDimensions()
        val leftGuardX = screenWidth * 0.30f      // Anti-Misclick: DILARANG X < 30% (tombol Back '<')
        val midMinX = screenWidth * 0.40f         // Anti-Misclick: DILARANG X 40%-60% (dropdown nomor soal)
        val midMaxX = screenWidth * 0.60f
        val minNextX = screenWidth * 0.75f        // Zona wajib Next (>): X > 75%
        val minNextY = screenHeight * 0.90f       // Zona wajib Next (>): Y > 90%

        if (root != null) {
            // Soal terakhir: JANGAN otomatis klik "Kumpulkan" agar user bisa crosscheck dulu sebelum submit
            val submitBtn = findBottomSubmitKumpulkanNode(root, screenWidth, screenHeight)
            if (submitBtn != null) {
                Log.i("AutoScannerService", "clickNextButton: tombol Kumpulkan terdeteksi -> berhenti untuk crosscheck manual")
                onOutcome(NavActionResult.SUBMIT_CLICKED)
                return
            }

            val nodes = collectNodesDeep(root)
            if (isLastQuestionScreen(nodes)) {
                Log.i("AutoScannerService", "clickNextButton: soal terakhir terdeteksi -> berhenti untuk crosscheck manual")
                onOutcome(NavActionResult.SUBMIT_CLICKED)
                return
            }

            val candidates = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
            collectClickableNodes(root, candidates)

            // HANYA klik area kanan bawah: X > 75% dan Y > 90% (node harus enabled)
            val nextNode = candidates
                .filter { (node, rect) ->
                    val cx = rect.centerX().toFloat()
                    val cy = rect.centerY().toFloat()
                    node.isClickable &&
                        node.isEnabled &&
                        rect.width() > 12 &&
                        rect.height() > 12 &&
                        cx >= leftGuardX &&
                        !(cx in midMinX..midMaxX) &&
                        cx > minNextX &&
                        cy > minNextY
                }
                .maxByOrNull { (_, rect) -> rect.centerX() }
                ?.first

            if (nextNode != null) {
                val rect = Rect()
                nextNode.getBoundsInScreen(rect)
                Log.i("AutoScannerService", "clickNextButton: spatial node bounds=$rect screen=${screenWidth}x${screenHeight}")
                clickChoiceNodeDirectOrGesture(nextNode) { ok ->
                    onOutcome(if (ok) NavActionResult.NEXT_CLICKED else NavActionResult.FAILED)
                }
                return
            }
        }

        // Fallback Blind Tap aman: strictly X > 75% (88%) dan Y > 90% (93.5%), menjauhi '<' dan dropdown tengah
        val blindX = (screenWidth * 0.88f).coerceIn(minNextX + 1f, (screenWidth - 1).coerceAtLeast(1).toFloat())
        val blindY = (screenHeight * 0.935f).coerceIn(minNextY + 1f, (screenHeight - 1).coerceAtLeast(1).toFloat())
        if (blindX < leftGuardX || blindX in midMinX..midMaxX || blindX <= minNextX || blindY <= minNextY) {
            onOutcome(NavActionResult.FAILED)
            return
        }
        Log.i("AutoScannerService", "clickNextButton: Blind Tap ($blindX, $blindY) screen=${screenWidth}x${screenHeight}")
        dispatchBlindTap(blindX, blindY) { ok ->
            onOutcome(if (ok) NavActionResult.NEXT_CLICKED else NavActionResult.FAILED)
        }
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
        // Pengaman Resume State berbasis teks murni (abaikan teks sangat pendek <20)
        if (cleanText.length >= 20 &&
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
                    val next = nodes[i + 1]
                    if (kotlin.math.abs(next.bounds.centerY() - nodes[i].bounds.centerY()) <= 90) {
                        return next
                    }
                    return nodes[i]
                }
            }

            nodes.firstOrNull {
                val t = it.text.trim()
                t.equals(upper.toString(), ignoreCase = true) || t.equals("$upper.", ignoreCase = true)
            }?.let { return it }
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

    // =========================================================================
    // Trigger Bubble di WindowManager AccessibilityService (Flags 100% sama Pop-up Navigasi)
    // =========================================================================
    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    private fun disguisedWindowTitle(): String {
        return if (::prefs.isInitialized && prefs.antiDetectEnabled) "SystemAssistOverlay" else "ClestialOverlay"
    }

    fun setTriggerBubbleSuppressedForIme(suppressed: Boolean) {
        runOnMain {
            mainHandler.removeCallbacks(restoreBubbleWatchdog)
            isBubbleSuppressedForIme = suppressed
            val view = triggerBubbleView
            val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
            if (suppressed) {
                if (view != null) {
                    view.alpha = 0f
                    view.visibility = View.GONE
                    val params = triggerBubbleParams
                    if (params != null && (view.isAttachedToWindow || view.parent != null)) {
                        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        try {
                            wm?.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                }
                mainHandler.postDelayed(restoreBubbleWatchdog, 2500L)
            } else {
                val volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (volume > 0) return@runOnMain
                if (view != null && isBubbleShowing) {
                    val params = triggerBubbleParams
                    if (params != null && (view.isAttachedToWindow || view.parent != null)) {
                        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        try {
                            wm?.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    updateTriggerBubbleUi(isContinuousRunning)
                } else if (!isBubbleShowing) {
                    showTriggerBubble()
                }
            }
        }
    }

    fun showTriggerBubble() {
        runOnMain {
            if (!isServiceBound) return@runOnMain
            val volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (volume > 0 || isBubbleSuppressedForIme) {
                return@runOnMain
            }

            if (isBubbleShowing) {
                updateTriggerBubbleUi(isContinuousRunning)
                return@runOnMain
            }

            val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also {
                windowManager = it
            }

            val density = resources.displayMetrics.density
            val sizePx = (24 * density).toInt().coerceAtLeast(1)
            val strokePx = (1 * density).toInt().coerceAtLeast(1)

            val bubble = triggerBubbleView ?: View(this).apply {
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#4D000000"))
                    setStroke(strokePx, Color.parseColor("#80FFFFFF"))
                }
                background = bg
                alpha = 0.4f
                isClickable = true
                isFocusable = false
            }.also { triggerBubbleView = it }

            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                x = 0
                y = 0
                title = disguisedWindowTitle()
            }

            val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
            var initialY = 0
            var initialTouchY = 0f
            var isDragging = false

            bubble.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialY = params.y
                        initialTouchY = event.rawY
                        isDragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (abs(dy) > touchSlop) {
                            isDragging = true
                            params.y = initialY + dy
                            try {
                                wm.updateViewLayout(bubble, params)
                            } catch (_: Exception) {
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!isDragging) {
                            handleTriggerBubbleClick()
                        }
                        true
                    }
                    else -> false
                }
            }

            try {
                if (bubble.isAttachedToWindow || bubble.parent != null) {
                    try {
                        wm.removeView(bubble)
                    } catch (_: Exception) {
                    }
                    isBubbleShowing = false
                }
                wm.addView(bubble, params)
                isBubbleShowing = true
                triggerBubbleParams = params
                updateTriggerBubbleUi(isContinuousRunning)
            } catch (e: IllegalStateException) {
                Log.w("AutoScannerService", "Trigger Bubble sudah terpasang di WindowManager", e)
                isBubbleShowing = true
                triggerBubbleParams = params
                updateTriggerBubbleUi(isContinuousRunning)
            } catch (e: Exception) {
                Log.e("AutoScannerService", "Gagal menambahkan Trigger Bubble di WindowManager Accessibility", e)
                isBubbleShowing = false
                if (isServiceBound) {
                    mainHandler.postDelayed({ showTriggerBubble() }, 1000L)
                }
            }
        }
    }

    fun hideTriggerBubble() {
        runOnMain {
            mainHandler.removeCallbacks(restoreBubbleWatchdog)
            isBubbleSuppressedForIme = false
            triggerBubbleView?.let { view ->
                val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
                try {
                    if (view.isAttachedToWindow || view.parent != null) {
                        wm?.removeView(view)
                    }
                } catch (_: Exception) {
                }
            }
            isBubbleShowing = false
        }
    }

    private fun handleTriggerBubbleClick() {
        if (!isContinuousRunning) {
            startAutoSolveLoop()
        } else {
            stopAutoSolveLoop()
        }
    }

    fun updateTriggerBubbleUi(isRunning: Boolean) {
        runOnMain {
            val view = triggerBubbleView ?: return@runOnMain
            if (isBubbleSuppressedForIme) {
                view.alpha = 0f
                view.visibility = View.GONE
                return@runOnMain
            }
            val density = resources.displayMetrics.density
            val strokePx = (1 * density).toInt().coerceAtLeast(1)
            val bg = view.background as? GradientDrawable
            if (isRunning) {
                view.visibility = View.VISIBLE
                bg?.setColor(Color.parseColor("#6600E676"))
                bg?.setStroke(strokePx, Color.parseColor("#CCFFFFFF"))
                view.alpha = 0.8f
            } else {
                view.visibility = View.VISIBLE
                bg?.setColor(Color.parseColor("#4D000000"))
                bg?.setStroke(strokePx, Color.parseColor("#80FFFFFF"))
                view.alpha = 0.4f
            }
        }
    }

    private fun registerVolumeObserver() {
        if (isVolumeObserverRegistered) return
        try {
            lastObservedMusicVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI,
                true,
                volumeObserver
            )
            isVolumeObserverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterVolumeObserver() {
        if (!isVolumeObserverRegistered) return
        try {
            contentResolver.unregisterContentObserver(volumeObserver)
        } catch (_: Exception) {
        } finally {
            isVolumeObserverRegistered = false
        }
    }

    private fun isBitmapAllBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        val steps = 12
        for (xi in 0 until steps) {
            val x = ((w * (xi + 0.5f)) / steps).toInt().coerceIn(0, w - 1)
            for (yi in 0 until steps) {
                val y = ((h * (yi + 0.5f)) / steps).toInt().coerceIn(0, h - 1)
                val px = bitmap.getPixel(x, y)
                if ((px and 0x00FFFFFF) != 0) {
                    return false
                }
            }
        }
        return true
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

    fun captureSilentScreenOnce(onResult: (Bitmap?, String?) -> Unit) {
        captureSoftScreenBitmap(onResult)
    }

    private fun captureSoftScreenBitmap(onResult: (Bitmap?, String?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(null, "Silent Screenshot butuh Android 11+ (MediaProjection dihapus)")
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
                                    if (softBitmap == null) {
                                        onResult(null, "Gagal menyalin hasil Silent Screenshot")
                                    } else if (isBitmapAllBlack(softBitmap)) {
                                        softBitmap.recycle()
                                        Log.w("AutoScannerService", "Silent Screenshot menghasilkan layar hitam (FLAG_SECURE)")
                                        onResult(null, "Screenshot layar hitam (diblokir FLAG_SECURE)")
                                    } else {
                                        onResult(softBitmap, null)
                                    }
                                } else {
                                    onResult(null, "Buffer Silent Screenshot kosong")
                                }
                            } catch (e: Exception) {
                                Log.e("AutoScannerService", "Gagal wrap screenshot hardwareBuffer", e)
                                onResult(null, "Gagal membaca Silent Screenshot: ${e.message ?: "error"}")
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w("AutoScannerService", "takeScreenshot onFailure code=$errorCode")
                            onResult(null, "Gagal Silent Screenshot (kode $errorCode, kemungkinan diblokir FLAG_SECURE)")
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e("AutoScannerService", "takeScreenshot exception", e)
                onResult(null, "Silent Screenshot error: ${e.message ?: "exception"}")
            }
        }, 120L)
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
