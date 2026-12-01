package com.clestial.keyboard.floating

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.clestial.keyboard.Prefs
import com.clestial.keyboard.R
import com.clestial.keyboard.autoanswer.AutoScannerService
import com.clestial.keyboard.math.AiRouterClient
import com.clestial.keyboard.math.OfflineMathAssistant
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Controller untuk jendela melayang AI WEB (`layout_ai_chat.xml`):
 * - Tema Dark/Neon selaras ClestialKeyboard.
 * - Mendukung Scan Layar penuh (Accessibility API >= Android 11 atau fallback MediaProjection)
 *   ke endpoint Gemini (`/v1/gemini/scan`) via OkHttp.
 * - Mendukung chat teks langsung melalui bilah input bawah dan auto-scroll ke bubble terbaru.
 */
class AiChatOverlayController(
    private val host: OverlayWindowHost,
    private val onClosed: () -> Unit,
    private val onRequestMediaProjectionScan: () -> Unit
) {

    companion object {
        private const val GEMINI_SCAN_URL =
            "https://celestial-api.lammaganteng.workers.dev/v1/gemini/scan"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private enum class ProviderTab(val label: String) {
        GEMINI("GEMINI"),
        GROK("GROK")
    }

    private val context: Context = host.hostContext
    private val prefs = Prefs(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private var chatView: View? = null
    private var chatParams: WindowManager.LayoutParams? = null
    var isShowing: Boolean = false
        private set

    private var activeTab = ProviderTab.GEMINI
    private var isProcessing = false

    private var tvStatusRef: TextView? = null
    private var btnTabGeminiRef: Button? = null
    private var btnTabGrokRef: Button? = null
    private var svChatRef: ScrollView? = null
    private var llMessagesRef: LinearLayout? = null
    private var llProcessingRef: View? = null
    private var etInputRef: EditText? = null
    private var btnSendRef: ImageButton? = null

    private fun dp(v: Float): Int = (v * context.resources.displayMetrics.density).toInt()

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureViewCreated() {
        if (chatView != null) return

        val themedContext = ContextThemeWrapper(context, R.style.Theme_ClestialKeyboard)
        val root = LayoutInflater.from(themedContext).inflate(R.layout.layout_ai_chat, null)

        val displayW = context.resources.displayMetrics.widthPixels
        val chatW = (displayW * 0.94f).toInt().coerceAtLeast(dp(280f))

        val params = host.createLayoutParams(
            width = chatW,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            x = 0,
            y = dp(18f)
        ).apply {
            ensureOverlayParams(this)
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

        root.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                imm.hideSoftInputFromWindow(v.windowToken, 0)
                setFocusable(false)
            }
            false
        }

        // Draggable header
        val header = root.findViewById<View>(R.id.aiChatHeader)
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        header.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (startX + (event.rawX - touchX)).toInt()
                    params.y = (startY + (event.rawY - touchY)).toInt()
                    safeUpdate(root, params)
                    true
                }
                else -> false
            }
        }

        tvStatusRef = root.findViewById(R.id.tvAiChatStatus)
        val btnClose = root.findViewById<ImageButton>(R.id.btnAiChatClose)
        val btnTabGemini = root.findViewById<Button>(R.id.btnTabGemini)
        val btnTabGrok = root.findViewById<Button>(R.id.btnTabGrok)
        val btnQuickScan = root.findViewById<View>(R.id.btnAiChatScan)
        val btnTrash = root.findViewById<ImageButton>(R.id.btnAiChatTrash)
        val svChat = root.findViewById<ScrollView>(R.id.svAiChat)
        val llMessages = root.findViewById<LinearLayout>(R.id.llAiChatMessages)
        val llProcessing = root.findViewById<View>(R.id.llAiChatProcessing)
        val etInput = root.findViewById<EditText>(R.id.etAiChatInput)
        val btnSend = root.findViewById<ImageButton>(R.id.btnAiChatSend)

        btnTabGeminiRef = btnTabGemini
        btnTabGrokRef = btnTabGrok
        svChatRef = svChat
        llMessagesRef = llMessages
        llProcessingRef = llProcessing
        etInputRef = etInput
        btnSendRef = btnSend

        svChat.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN || ev.action == MotionEvent.ACTION_MOVE) {
                v.parent?.requestDisallowInterceptTouchEvent(true)
            }
            false
        }

        // Aktifkan input keyboard pada EditText overlay
        fun focusInputField(v: View) {
            setFocusable(true)
            v.requestFocus()
            mainHandler.postDelayed({
                v.requestFocus()
                imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
            }, 90L)
        }
        etInput.isFocusable = true
        etInput.isFocusableInTouchMode = true
        etInput.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) focusInputField(v)
        }
        etInput.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN || ev.action == MotionEvent.ACTION_UP) {
                focusInputField(v)
            }
            false
        }
        etInput.setOnClickListener { v -> focusInputField(v) }
        etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedMessage()
                true
            } else {
                false
            }
        }

        btnClose.setOnClickListener { hide() }
        btnTabGemini.setOnClickListener { selectProviderTab(ProviderTab.GEMINI) }
        btnTabGrok.setOnClickListener { selectProviderTab(ProviderTab.GROK) }
        btnQuickScan.setOnClickListener { scanScreenToChat() }
        btnTrash.setOnClickListener { clearConversation() }
        btnSend.setOnClickListener { sendTypedMessage() }

        chatView = root
        chatParams = params

        selectProviderTab(ProviderTab.GEMINI)
        setProcessingState(false)
        addWelcomeHintIfEmpty()
    }

    private fun selectProviderTab(tab: ProviderTab) {
        activeTab = tab
        val geminiOn = (tab == ProviderTab.GEMINI)
        btnTabGeminiRef?.apply {
            setBackgroundResource(if (geminiOn) R.drawable.bg_floating_pill_on else R.drawable.bg_floating_pill)
            setTextColor(if (geminiOn) Color.WHITE else Color.parseColor("#9E9E9E"))
        }
        btnTabGrokRef?.apply {
            setBackgroundResource(if (!geminiOn) R.drawable.bg_floating_pill_on else R.drawable.bg_floating_pill)
            setTextColor(if (!geminiOn) Color.WHITE else Color.parseColor("#9E9E9E"))
        }
    }

    fun show() {
        ensureViewCreated()
        val v = chatView ?: return
        val p = chatParams ?: return
        safeAdd(v, p)
        v.visibility = View.VISIBLE
        applyNavMode(v, prefs.hideNavigationEnabled)
        isShowing = true
        scrollToBottom()
    }

    fun hideSilentlyForCapture() {
        chatView?.visibility = View.GONE
        isShowing = false
    }

    fun hide(notifyClosed: Boolean = true) {
        chatView?.let { v ->
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(v.windowToken, 0)
            v.visibility = View.GONE
        }
        setFocusable(false)
        isShowing = false
        if (notifyClosed) {
            onClosed()
        }
    }

    fun applyThemeDisguiseAndNav(title: String, hideNav: Boolean) {
        val v = chatView ?: return
        val p = chatParams ?: return
        p.title = title
        safeUpdate(v, p)
        applyNavMode(v, hideNav)
    }

    fun clearConversation() {
        llMessagesRef?.removeAllViews()
        setProcessingState(false)
        addWelcomeHintIfEmpty()
    }

    /**
     * Memicu "Scan Layar":
     * 1. Membuka layout_ai_chat.xml (disembunyikan sesaat saat snapshot agar soal di belakang terekam bersih).
     * 2. Mengambil screenshot layar penuh via Accessibility API (>= Android 11) atau MediaProjection.
     * 3. Menampilkan screenshot di User Bubble putih, ubah status ke "Memproses...", lalu kirim Base64 ke /v1/gemini/scan.
     */
    fun scanScreenToChat() {
        ensureViewCreated()
        val root = chatView ?: return
        val params = chatParams ?: return

        safeAdd(root, params)
        // Gunakan INVISIBLE sesaat (120ms) selama snapshot API agar UI chat tidak menutupi layar soal
        root.visibility = View.INVISIBLE
        isShowing = true

        val accService = AutoScannerService.instance
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val lockState = am?.lockTaskModeState ?: ActivityManager.LOCK_TASK_MODE_NONE
        val isPinned = lockState == ActivityManager.LOCK_TASK_MODE_PINNED ||
            lockState == ActivityManager.LOCK_TASK_MODE_LOCKED ||
            (accService?.isScreenPinned() == true)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && isPinned) {
            hideSilentlyForCapture()
            Toast.makeText(context, "Vision butuh Android 11+ di Pin Mode", Toast.LENGTH_LONG).show()
            return
        }

        if (accService != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            accService.captureFullScreenBitmap { capturedBitmap ->
                mainHandler.post {
                    if (capturedBitmap != null) {
                        show()
                        processCapturedScreenBitmap(capturedBitmap)
                    } else if (isPinned) {
                        hideSilentlyForCapture()
                        Toast.makeText(context, "Screenshot diblokir aplikasi di Pin Mode", Toast.LENGTH_SHORT).show()
                    } else {
                        hideSilentlyForCapture()
                        onRequestMediaProjectionScan()
                    }
                }
            }
        } else {
            hideSilentlyForCapture()
            if (isPinned) {
                Toast.makeText(context, "Vision butuh Android 11+ di Pin Mode", Toast.LENGTH_LONG).show()
            } else {
                onRequestMediaProjectionScan()
            }
        }
    }

    fun processCapturedScreenBitmap(sourceBitmap: Bitmap) {
        show()
        selectProviderTab(ProviderTab.GEMINI)

        val thumbBitmap = createSafeThumbnail(sourceBitmap, maxWidth = 460)
        addUserBubble(
            text = "📸 Scan Layar (Gemini Vision)",
            screenshotThumb = thumbBitmap
        )
        setProcessingState(true)

        executor.execute {
            val base64Jpeg = try {
                ScreenOcrProcessor.bitmapToBase64Jpeg(sourceBitmap, quality = 75, maxSide = 1280)
            } catch (_: Exception) {
                ""
            } finally {
                if (thumbBitmap !== sourceBitmap && !sourceBitmap.isRecycled) {
                    sourceBitmap.recycle()
                }
            }

            if (base64Jpeg.isBlank()) {
                mainHandler.post {
                    setProcessingState(false)
                    addAiBubble("Gagal mengonversi tangkapan layar ke Base64.", ProviderTab.GEMINI.label)
                }
                return@execute
            }

            sendScreenshotToGeminiEndpoint(base64Jpeg)
        }
    }

    private fun sendScreenshotToGeminiEndpoint(base64Jpeg: String) {
        val bodyJson = JSONObject().apply {
            put("image", base64Jpeg)
        }.toString()

        val reqBuilder = Request.Builder()
            .url(GEMINI_SCAN_URL)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))

        val jwt = prefs.licenseJwtToken.trim()
        if (jwt.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $jwt")
        }

        httpClient.newCall(reqBuilder.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e("AiChatScan", "Gagal memindai, coba lagi", e)
                mainHandler.post {
                    setProcessingState(false)
                    Toast.makeText(context, "Gagal memindai, coba lagi", Toast.LENGTH_SHORT).show()
                    addAiBubble("Gagal memindai, coba lagi", ProviderTab.GEMINI.label)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val rawBody = response.use { res -> res.body?.string().orEmpty() }
                val ok = response.isSuccessful
                val httpCode = response.code

                if (!ok) {
                    Log.e("AiChatScan", "Gagal memindai HTTP $httpCode: ${rawBody.take(300)}")
                    mainHandler.post {
                        setProcessingState(false)
                        Toast.makeText(context, "Gagal memindai, coba lagi", Toast.LENGTH_SHORT).show()
                        addAiBubble("Gagal memindai, coba lagi", ProviderTab.GEMINI.label)
                    }
                    return
                }

                val extractedRaw = extractGeminiReplyText(rawBody)
                if (extractedRaw.isBlank()) {
                    Log.e("AiChatScan", "Gagal parsing balasan Gemini: ${rawBody.take(300)}")
                    mainHandler.post {
                        setProcessingState(false)
                        Toast.makeText(context, "Gagal memindai, coba lagi", Toast.LENGTH_SHORT).show()
                        addAiBubble("Gagal memindai, coba lagi", ProviderTab.GEMINI.label)
                    }
                    return
                }

                val displayText = AiRouterClient.formatGeminiScanOutput(extractedRaw)
                mainHandler.post {
                    setProcessingState(false)
                    addAiBubble(displayText, ProviderTab.GEMINI.label)
                }
            }
        })
    }

    private fun extractGeminiReplyText(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("{")) {
            try {
                val obj = JSONObject(trimmed)
                val directText = obj.optString("text", "").trim()
                if (directText.isNotEmpty()) return directText

                val candidates = obj.optJSONArray("candidates")
                if (candidates != null && candidates.length() > 0) {
                    val parts = candidates.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                    val candText = parts?.optJSONObject(0)?.optString("text", "")?.trim().orEmpty()
                    if (candText.isNotEmpty()) return candText
                }
                return ""
            } catch (_: Exception) {
                return trimmed
            }
        }
        return trimmed
    }

    private fun sendTypedMessage() {
        val et = etInputRef ?: return
        val msg = et.text.toString().trim()
        if (msg.isEmpty()) {
            Toast.makeText(context, "Ketik pesan terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        et.setText("")

        addUserBubble(text = msg)
        setProcessingState(true)

        val currentTabLabel = activeTab.label
        if (!AiRouterClient.hasConfiguredEndpoint(prefs)) {
            val offlineMath = OfflineMathAssistant.trySolveMathQuestion(msg)
            setProcessingState(false)
            if (offlineMath != null) {
                addAiBubble(offlineMath, "$currentTabLabel • Offline")
            } else {
                addAiBubble(
                    "Endpoint AI belum dikonfigurasi. Gunakan tombol Scan Layar untuk Gemini Vision atau isi API Key di Pengaturan.",
                    currentTabLabel
                )
            }
            return
        }

        AiRouterClient.askQuestion(prefs, msg) { res ->
            mainHandler.post {
                setProcessingState(false)
                if (res.ok && res.text.isNotBlank()) {
                    addAiBubble(res.text.trim(), currentTabLabel)
                } else {
                    val fallback = OfflineMathAssistant.trySolveMathQuestion(msg)
                    val out = fallback ?: "Error: ${res.error.ifBlank { "Gagal memproses pesan" }}"
                    addAiBubble(out, currentTabLabel)
                }
            }
        }
    }

    private fun setProcessingState(processing: Boolean) {
        isProcessing = processing
        llProcessingRef?.visibility = if (processing) View.VISIBLE else View.GONE
        tvStatusRef?.apply {
            if (processing) {
                text = "Memproses..."
                setTextColor(Color.parseColor("#D1A3FF"))
            } else {
                text = "siap"
                setTextColor(Color.parseColor("#9E9E9E"))
            }
        }
        btnSendRef?.isEnabled = !processing
        btnSendRef?.alpha = if (processing) 0.5f else 1f
        if (processing) scrollToBottom()
    }

    private fun addWelcomeHintIfEmpty() {
        val container = llMessagesRef ?: return
        if (container.childCount > 0) return
        addAiBubble(
            "Siap memindai soal di layar ke Gemini atau menjawab pertanyaan teks.",
            ProviderTab.GEMINI.label
        )
    }

    private fun addUserBubble(text: String, screenshotThumb: Bitmap? = null) {
        val container = llMessagesRef ?: return
        val maxBubbleW = (context.resources.displayMetrics.widthPixels * 0.72f).toInt()

        val row = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
            gravity = Gravity.END
            orientation = LinearLayout.HORIZONTAL
        }

        val bubble = LinearLayout(context).apply {
            setBackgroundResource(R.drawable.bg_chat_bubble_user)
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11f), dp(8f), dp(11f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        if (screenshotThumb != null) {
            val iv = ImageView(context).apply {
                setImageBitmap(screenshotThumb)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                maxWidth = maxBubbleW - dp(22f)
                maxHeight = dp(130f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6f) }
            }
            bubble.addView(iv)
        }

        if (text.isNotBlank()) {
            val tv = TextView(context).apply {
                this.text = text
                setTextColor(Color.parseColor("#140F1C"))
                setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL))
                textSize = 12.5f
                setLineSpacing(dp(2f).toFloat(), 1f)
                maxWidth = maxBubbleW - dp(22f)
            }
            bubble.addView(tv)
        }

        row.addView(bubble)
        container.addView(row)
        scrollToBottom()
    }

    private fun addAiBubble(text: String, providerLabel: String) {
        val container = llMessagesRef ?: return
        val maxBubbleW = (context.resources.displayMetrics.widthPixels * 0.78f).toInt()

        val row = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
            gravity = Gravity.START
            orientation = LinearLayout.HORIZONTAL
        }

        val bubble = LinearLayout(context).apply {
            setBackgroundResource(R.drawable.bg_chat_bubble_ai)
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11f), dp(8f), dp(11f), dp(9f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Jawaban AI Web", text))
                Toast.makeText(context, "Jawaban disalin ke papan klip", Toast.LENGTH_SHORT).show()
            }
        }

        val tvBadge = TextView(context).apply {
            this.text = providerLabel
            setTextColor(Color.parseColor("#D1A3FF"))
            textSize = 10f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(3f) }
        }

        val tvBody = TextView(context).apply {
            this.text = text
            setTextColor(Color.parseColor("#F8FAFC"))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            textSize = 12.5f
            setLineSpacing(dp(2f).toFloat(), 1f)
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            maxWidth = maxBubbleW - dp(22f)
            if (text.length > 14) {
                minWidth = (maxBubbleW * 0.68f).toInt().coerceAtMost(maxBubbleW - dp(22f))
            }
        }

        bubble.addView(tvBadge)
        bubble.addView(tvBody)
        row.addView(bubble)
        container.addView(row)
        scrollToBottom()
    }

    private fun scrollToBottom() {
        val sv = svChatRef ?: return
        sv.post {
            sv.fullScroll(View.FOCUS_DOWN)
        }
        sv.postDelayed({
            sv.fullScroll(View.FOCUS_DOWN)
        }, 60L)
    }

    private fun createSafeThumbnail(bitmap: Bitmap, maxWidth: Int): Bitmap {
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        val targetW = if (w > maxWidth) maxWidth else max(1, (w * 0.5f).roundToInt())
        val ratio = targetW.toFloat() / w.toFloat()
        val targetH = (h * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    private fun ensureOverlayParams(params: WindowManager.LayoutParams) {
        if (context is AccessibilityService) {
            params.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
        params.title = if (prefs.antiDetectEnabled) "SystemAssistOverlay" else "ClestialOverlay"
        params.flags = params.flags or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        params.format = PixelFormat.TRANSLUCENT
    }

    private fun setFocusable(focusable: Boolean) {
        val v = chatView ?: return
        val p = chatParams ?: return
        val hasNotFocusable = (p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
        val wantNotFocusable = !focusable
        if (hasNotFocusable == wantNotFocusable) return
        p.flags = if (focusable) {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        safeUpdate(v, p)
    }

    @Suppress("DEPRECATION")
    private fun applyNavMode(view: View?, hideNav: Boolean) {
        if (view == null) return
        view.systemUiVisibility = if (hideNav) {
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.windowInsetsController?.let { controller ->
                if (hideNav) {
                    controller.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsets.Type.navigationBars() or WindowInsets.Type.statusBars())
                } else {
                    controller.show(WindowInsets.Type.navigationBars() or WindowInsets.Type.statusBars())
                }
            }
        }
    }

    private fun safeAdd(view: View, params: WindowManager.LayoutParams) {
        ensureOverlayParams(params)
        applyNavMode(view, prefs.hideNavigationEnabled)
        if (!view.isAttachedToWindow) {
            try {
                host.addOverlayView(view, params)
            } catch (_: Exception) {
            }
        }
    }

    private fun safeUpdate(view: View?, params: WindowManager.LayoutParams) {
        if (view != null && view.isAttachedToWindow) {
            try {
                host.updateOverlayView(view, params)
            } catch (_: Exception) {
            }
        }
    }

    fun destroy() {
        mainHandler.removeCallbacksAndMessages(null)
        httpClient.dispatcher.cancelAll()
        executor.shutdownNow()
        chatView?.let {
            if (it.isAttachedToWindow) {
                try {
                    host.removeOverlayView(it)
                } catch (_: Exception) {
                }
            }
        }
        chatView = null
        chatParams = null
        isShowing = false
    }
}
