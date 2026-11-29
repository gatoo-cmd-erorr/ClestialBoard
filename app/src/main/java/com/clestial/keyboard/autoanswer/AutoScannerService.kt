package com.clestial.keyboard.autoanswer

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.clestial.keyboard.Prefs
import com.clestial.keyboard.floating.ScreenOcrProcessor
import com.clestial.keyboard.math.AiRouterClient
import java.util.Locale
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

        private const val MAX_SCROLL_STEPS = 3
        private const val MAX_NEXT_SWIPES = 3
        private const val SCROLL_SETTLE_DELAY_MS = 450L
        private const val RESTORE_SCROLL_DELAY_MS = 320L
        private const val AUTO_DEBOUNCE_MS = 1500L
        private const val EVENT_THROTTLE_MS = 1500L
        private const val NEXT_SETTLE_DELAY_MS = 1500L
        private const val PIN_BYPASS_COOLDOWN_MS = 2500L
    }

    private lateinit var prefs: Prefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private var immersiveOverlayView: View? = null

    private var lastQuestionText: String = ""
    private var blindTapAttemptedForStem: String = ""
    private var lastAnswerTimeMs: Long = 0L
    private var lastEventThrottleMs: Long = 0L
    private var lastPinBypassMs: Long = 0L
    private var cachedLauncherPackage: String? = null
    private var isScanningOrAnswering = false
    private var pendingClickRunnable: Runnable? = null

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
        isContinuousRunning = false
        val info = serviceInfo
        if (info != null) {
            info.flags = 0
            serviceInfo = info
        }
        if (prefs.hideNavigationEnabled) {
            setImmersiveMode(true)
        }
        onStatusChangedListener?.invoke(true)
    }

    private fun resolveDefaultLauncherPackage(): String? {
        if (cachedLauncherPackage != null) return cachedLauncherPackage
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            resolved?.activityInfo?.packageName?.also { cachedLauncherPackage = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun isIgnoredPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        if (pkg == packageName || pkg == "com.android.systemui") return true
        if (pkg == resolveDefaultLauncherPackage()) return true
        val lower = pkg.lowercase(Locale.ROOT)
        return lower.contains("launcher") ||
            lower.contains("trebuchet") ||
            lower == "com.miui.home" ||
            lower == "com.transsion.hilauncher" ||
            lower == "com.transsion.xoslauncher" ||
            lower == "com.oppo.launcher" ||
            lower == "com.bbk.launcher2" ||
            lower == "com.huawei.android.launcher"
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!::prefs.isInitialized) prefs = Prefs(this)
        val eventPkg = event.packageName?.toString()
        if (isIgnoredPackage(eventPkg)) return

        val eventType = event.eventType
        val now = System.currentTimeMillis()
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (now - lastPinBypassMs >= PIN_BYPASS_COOLDOWN_MS) {
                if (detectAndBypassPinning()) {
                    lastPinBypassMs = now
                    return
                }
            }
        }

        if (!prefs.autoAnswerEnabled || !isContinuousRunning) return

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            if (now - lastEventThrottleMs < EVENT_THROTTLE_MS) return
            lastEventThrottleMs = now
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
        stopGeneration()
        setImmersiveMode(false)
        mainHandler.removeCallbacksAndMessages(null)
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
        lastQuestionText = ""
        blindTapAttemptedForStem = ""
        scanAndSolve(fromAutoEvent = false)
    }

    fun startAutoKkm() {
        isContinuousRunning = true
        isKkmMode = true
        lastQuestionText = ""
        blindTapAttemptedForStem = ""
        scanAndSolve(fromAutoEvent = false)
    }

    fun stopGeneration() {
        isContinuousRunning = false
        isScanningOrAnswering = false
        pendingClickRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClickRunnable = null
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
        scanAndSolve(fromAutoEvent = true)
    }

    fun triggerAutoAnswer(fromAutoEvent: Boolean = false, onDone: (Boolean, String) -> Unit) {
        scanAndSolve(fromAutoEvent = fromAutoEvent, onDone = onDone)
    }

    fun scanAndSolve(fromAutoEvent: Boolean = false, onDone: (Boolean, String) -> Unit = { _, _ -> }) {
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
        if (isContinuousRunning && checkIfExamFinished(initialNodes)) {
            stopGeneration()
            emitStatus("Ujian selesai / tombol kumpulkan terdeteksi. Loop dihentikan.")
            onDone(false, "Ujian selesai.")
            return
        }

        val stitchedTexts = LinkedHashSet<String>()
        initialNodes.forEach { stitchedTexts.add(it.text) }

        val initialText = stitchedTexts.joinToString("\n").trim()
        val initialParsed = extractQuestionAndOptions(initialNodes, initialText)
        val question = initialParsed.first

        // Validasi ketat: minimal 10 karakter dan harus ada indikasi soal
        if (initialText.length < 10) {
            isScanningOrAnswering = false
            onDone(false, "Teks layar terlalu pendek (< 10 karakter).")
            return
        }
        if (question == null && (fromAutoEvent || !hasQuestionIndicator(initialNodes, initialText))) {
            isScanningOrAnswering = false
            onDone(false, "Tidak ada indikasi soal di layar.")
            return
        }

        val dedupeKey = question?.questionText?.trim()?.ifEmpty { initialText } ?: initialText
        if (dedupeKey == lastQuestionText && lastQuestionText.isNotEmpty()) {
            isScanningOrAnswering = false
            if (isContinuousRunning) {
                if (blindTapAttemptedForStem == lastQuestionText) {
                    stopGeneration()
                    emitStatus("Soal tidak berubah setelah percobaan Next. Mode kontinu dihentikan.")
                } else {
                    clickNextButton(0)
                }
            }
            onDone(false, "Soal ini sudah diproses sebelumnya.")
            return
        }

        if (!needsFallbackScroll(initialNodes, question)) {
            processExtractedContent(
                fullStitchedText = initialText,
                parsedQuestion = question,
                fromAutoEvent = fromAutoEvent,
                onDone = onDone
            )
            return
        }

        emitStatus("Teks terpotong, melakukan fallback auto-scroll...")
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

    private fun hasQuestionIndicator(nodes: List<ScannedNode>, text: String): Boolean {
        if (text.length < 10) return false
        val hasQMarkOrNumber = text.contains("?") ||
            Regex("""(?m)^\s*\d{1,3}[\.\)]\s+\S+""").containsMatchIn(text) ||
            Regex("""\b(pilihlah|manakah|berikut ini|kecuali|jawablah|pernyataan)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        if (!hasQMarkOrNumber) return false
        if (nodes.isEmpty()) return true
        val optionLikeCount = nodes.count { it.node.isClickable || it.node.isCheckable }
        return optionLikeCount >= 2 || text.length >= 25
    }

    private fun hasImageContent(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("Image", ignoreCase = true) || cls.contains("WebView", ignoreCase = true)) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (hasImageContent(node.getChild(i))) return true
        }
        return false
    }

    private fun collectNodesDeep(root: AccessibilityNodeInfo): List<ScannedNode> {
        val out = ArrayList<ScannedNode>()
        val seenKeys = HashSet<String>()
        traverseNodesDeep(root, out, seenKeys)
        return out
    }

    private fun traverseNodesDeep(
        node: AccessibilityNodeInfo?,
        out: MutableList<ScannedNode>,
        seenKeys: MutableSet<String>
    ) {
        if (node == null) return
        if (node.packageName?.toString() == packageName) return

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
        val totalChars = nodes.sumOf { it.text.length }
        if (nodes.isEmpty() || question == null || totalChars < 10) return false
        val hasEllipsis = nodes.any {
            it.text.endsWith("...") || it.text.endsWith("…")
        }
        if (hasEllipsis) return true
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
        val dm = resources.displayMetrics
        val x = (dm.widthPixels * 0.50f).coerceIn(1f, dm.widthPixels - 1f)
        val startY = (dm.heightPixels * startYRatio).coerceIn(1f, dm.heightPixels - 1f)
        val endY = (dm.heightPixels * endYRatio).coerceIn(1f, dm.heightPixels - 1f)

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
        if (cleanText.length < 10) {
            isScanningOrAnswering = false
            onDone(false, "Tidak ada teks soal yang memadai (< 10 karakter).")
            return
        }
        if (parsedQuestion == null && (fromAutoEvent || !hasQuestionIndicator(emptyList(), cleanText))) {
            isScanningOrAnswering = false
            onDone(false, "Tidak ada indikasi soal di layar.")
            return
        }

        val stemKey = parsedQuestion?.questionText?.trim()?.ifEmpty { cleanText } ?: cleanText
        if ((stemKey == lastQuestionText || cleanText == lastQuestionText) && lastQuestionText.isNotEmpty()) {
            isScanningOrAnswering = false
            onDone(false, "Soal ini sama persis, lewati permintaan ganda.")
            return
        }
        lastQuestionText = stemKey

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
            solveWithTextOrImageFallback(cleanText, parsedQuestion) { solution ->
                isScanningOrAnswering = false
                onAnswerResultListener?.invoke(solution)

                if (!solution.ok) {
                    lastQuestionText = ""
                    onDone(false, solution.error ?: "Gagal menentukan jawaban.")
                    return@solveWithTextOrImageFallback
                }

                lastAnswerTimeMs = System.currentTimeMillis()
                answeredCount++
                onProgressUpdateListener?.invoke(answeredCount, totalQuestionsEstimate)

                copyToClipboard(solution)

                if (prefs.autoAnswerMode == Prefs.MODE_KEY_ONLY) {
                    val label = solution.selectedOption?.toString() ?: solution.optionText.take(24)
                    emitStatus("Mode Kunci & Salin: [$label] tersalin ke papan klip.")
                    onDone(true, "Kunci [$label] disalin ke papan klip.")
                    return@solveWithTextOrImageFallback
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
                        if (isContinuousRunning) {
                            mainHandler.postDelayed({
                                if (isContinuousRunning) clickNextButton(0)
                            }, 700L)
                        }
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
                        if (isContinuousRunning) {
                            mainHandler.postDelayed({
                                if (isContinuousRunning) clickNextButton(0)
                            }, 750L)
                        }
                    }
                }
                pendingClickRunnable = runnable
                mainHandler.postDelayed(runnable, clickDelayMs)
            }
        }, preApiDelayMs)
    }

    private fun solveWithTextOrImageFallback(
        fullStitchedText: String,
        parsedQuestion: AbcdQuestion?,
        onDone: (AbcdSolutionResult) -> Unit
    ) {
        val currentRoot = rootInActiveWindow
        val shortStem = (parsedQuestion?.questionText?.length ?: fullStitchedText.length) < 28
        if (shortStem &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            AiRouterClient.hasConfiguredEndpoint(prefs) &&
            hasImageContent(currentRoot)
        ) {
            val dm = resources.displayMetrics
            captureRegionSilentBitmap(0, 0, dm.widthPixels, dm.heightPixels) { bmp ->
                if (bmp != null) {
                    val b64 = ScreenOcrProcessor.bitmapToBase64Jpeg(bmp)
                    bmp.recycle()
                    val visionPrompt = """
Lihat gambar soal ujian/kuis ini dengan teliti.
Jawab WAJIB dalam 3 baris berikut:
KUNCI: [Huruf pilihan A/B/C/D/E atau jawaban singkat]
JAWABAN_TEKS: [Teks persis pilihan/jawaban di layar]
PENJELASAN: [Penjelasan singkat 1-2 kalimat]
""".trimIndent()
                    AiRouterClient.askVision(prefs, b64, visionPrompt) { res ->
                        if (res.ok && res.text.isNotBlank()) {
                            onDone(parseFreeformAiResponse(res.text))
                        } else {
                            solveWithAiOrFallback(fullStitchedText, parsedQuestion, onDone)
                        }
                    }
                } else {
                    solveWithAiOrFallback(fullStitchedText, parsedQuestion, onDone)
                }
            }
            return
        }
        solveWithAiOrFallback(fullStitchedText, parsedQuestion, onDone)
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
            ?: Regex("""(?:jawaban|pilihan|opsi)\s*(?:yang\s+benar\s*)?(?:adalah|:)?\s*[\(\[]?([A-Ea-e])[\)\]\.]?(?:\s|$)""", RegexOption.IGNORE_CASE).find(clean)
            ?: Regex("""^\s*[\(\[]?([A-Ea-e])[\)\]\.](\s|$)""", RegexOption.MULTILINE).find(clean)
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

    fun checkIfExamFinished(): Boolean {
        val root = rootInActiveWindow ?: return false
        return checkIfExamFinished(collectNodesDeep(root))
    }

    private fun checkIfExamFinished(nodes: List<ScannedNode>): Boolean {
        val finishKeywords = listOf("selesai", "kumpulkan", "akhiri ujian", "kirim jawaban", "finish exam", "submit all")
        return nodes.any { item ->
            val lower = item.text.trim().lowercase(Locale.ROOT)
            lower.length <= 40 && finishKeywords.any { kw ->
                lower == kw || (item.node.isClickable && lower.contains(kw))
            }
        }
    }

    fun clickNextButton(swipeAttempt: Int = 0) {
        if (!isContinuousRunning) return
        val root = rootInActiveWindow ?: run {
            stopGeneration()
            emitStatus("Jendela ujian tidak aktif. Mode kontinu dihentikan.")
            return
        }
        val nodes = collectNodesDeep(root)
        if (checkIfExamFinished(nodes)) {
            stopGeneration()
            emitStatus("Ujian selesai / tombol Kumpulkan terdeteksi. Loop dihentikan.")
            return
        }

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.toFloat()
        val screenH = dm.heightPixels.toFloat()

        // a. Cari text / contentDescription tombol Next
        val nextLabels = listOf("berikutnya", "selanjutnya", "next", ">", "lanjut")
        val textMatch = nodes.firstOrNull { item ->
            val lower = item.text.trim().lowercase(Locale.ROOT)
            lower.length <= 28 && nextLabels.any { lbl ->
                lower == lbl || lower.contains(lbl)
            }
        }

        // b. Spasial (Ikon di kanan bawah): centerX > 60% dan centerY > 70%
        val spatialMatch = if (textMatch == null) {
            val optionPattern = Regex("""^[\(\[]?[A-Ea-e][\)\]\.\:\-](\s|$)""")
            nodes.lastOrNull { item ->
                val clickableOrIcon = item.node.isClickable ||
                    item.node.className?.toString()?.contains("Button", ignoreCase = true) == true ||
                    item.node.className?.toString()?.contains("Image", ignoreCase = true) == true
                clickableOrIcon &&
                    item.visible &&
                    !optionPattern.containsMatchIn(item.text) &&
                    item.bounds.centerX() > (screenW * 0.6f) &&
                    item.bounds.centerY() > (screenH * 0.7f)
            }
        } else {
            null
        }

        val nextNode = textMatch ?: spatialMatch
        if (nextNode != null) {
            emitStatus("Mengklik tombol Next (${nextNode.text.take(20)})...")
            clickNodeWithHumanization(nextNode.node) { clicked ->
                if (!clicked) {
                    if (swipeAttempt < MAX_NEXT_SWIPES) {
                        dispatchVerticalSwipe(0.75f, 0.25f) {
                            mainHandler.postDelayed({ clickNextButton(swipeAttempt + 1) }, SCROLL_SETTLE_DELAY_MS)
                        }
                    } else {
                        stopGeneration()
                        emitStatus("Gagal klik tombol Next. Mode kontinu dihentikan.")
                    }
                    return@clickNodeWithHumanization
                }
                mainHandler.postDelayed({
                    if (isContinuousRunning) {
                        scanAndSolve(fromAutoEvent = false)
                    }
                }, NEXT_SETTLE_DELAY_MS)
            }
            return
        }

        if (swipeAttempt < MAX_NEXT_SWIPES) {
            emitStatus("Mencari tombol Next (swipe ${swipeAttempt + 1}/$MAX_NEXT_SWIPES)...")
            dispatchVerticalSwipe(startYRatio = 0.75f, endYRatio = 0.25f) { ok ->
                if (!ok) {
                    stopGeneration()
                    emitStatus("Swipe pencarian Next gagal. Mode kontinu dihentikan.")
                    return@dispatchVerticalSwipe
                }
                mainHandler.postDelayed({
                    if (isContinuousRunning) {
                        clickNextButton(swipeAttempt + 1)
                    }
                }, SCROLL_SETTLE_DELAY_MS)
            }
            return
        }

        // c. Blind Tap ke (X = 85%, Y = 90%) setelah maks 3x swipe
        if (blindTapAttemptedForStem != lastQuestionText) {
            blindTapAttemptedForStem = lastQuestionText
            val tapX = (screenW * 0.85f).coerceIn(1f, screenW - 1f)
            val tapY = (screenH * 0.90f).coerceIn(1f, screenH - 1f)
            emitStatus("Mencoba blind tap tombol Next di kanan bawah...")
            dispatchCoordinateTap(tapX, tapY) { ok ->
                if (!ok) {
                    stopGeneration()
                    emitStatus("Tombol Next tidak ditemukan setelah $MAX_NEXT_SWIPES swipe. Mode kontinu dimatikan.")
                    return@dispatchCoordinateTap
                }
                mainHandler.postDelayed({
                    if (isContinuousRunning) {
                        scanAndSolve(fromAutoEvent = false)
                    }
                }, NEXT_SETTLE_DELAY_MS)
            }
        } else {
            stopGeneration()
            emitStatus("Tombol Next gagal setelah $MAX_NEXT_SWIPES swipe. Mode kontinu dimatikan.")
        }
    }

    private fun dispatchCoordinateTap(x: Float, y: Float, onComplete: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            onComplete(false)
            return
        }
        val dm = resources.displayMetrics
        val tapX = (x + Random.nextInt(-10, 10)).coerceIn(1f, dm.widthPixels - 1f)
        val tapY = (y + Random.nextInt(-10, 10)).coerceIn(1f, dm.heightPixels - 1f)
        val path = Path().apply { moveTo(tapX, tapY) }
        val duration = Random.nextLong(65L, 115L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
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

    private fun clickNodeWithHumanization(node: AccessibilityNodeInfo, onComplete: (Boolean) -> Unit) {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            onComplete(true)
            return
        }

        var parent = node.parent
        while (parent != null) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                onComplete(true)
                return
            }
            parent = parent.parent
        }

        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            onComplete(false)
            return
        }

        val dm = resources.displayMetrics
        val jitterX = Random.nextInt(-10, 10)
        val jitterY = Random.nextInt(-10, 10)
        val tapX = (rect.centerX() + jitterX).coerceIn(1, dm.widthPixels - 1).toFloat()
        val tapY = (rect.centerY() + jitterY).coerceIn(1, dm.heightPixels - 1).toFloat()

        val path = Path().apply { moveTo(tapX, tapY) }
        val duration = Random.nextLong(65L, 115L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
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
                                    val safeX = cropX.coerceIn(0, softBitmap.width - 1)
                                    val safeY = cropY.coerceIn(0, softBitmap.height - 1)
                                    val safeW = cropW.coerceAtMost(softBitmap.width - safeX).coerceAtLeast(1)
                                    val safeH = cropH.coerceAtMost(softBitmap.height - safeY).coerceAtLeast(1)
                                    val cropped = Bitmap.createBitmap(softBitmap, safeX, safeY, safeW, safeH)
                                    softBitmap.recycle()
                                    onResult(cropped)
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
}
