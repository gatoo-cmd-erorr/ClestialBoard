package com.clestial.keyboard.floating

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.clestial.keyboard.Prefs
import com.clestial.keyboard.autoanswer.AutoScannerService
import kotlin.math.abs

class OverlayAccessibilityService : AccessibilityService(), OverlayWindowHost {

    companion object {
        @Volatile
        var instance: OverlayAccessibilityService? = null
            private set

        val isRunning: Boolean
            get() = instance != null

        @Volatile
        var isTriggerBubbleActive: Boolean = false
    }

    private lateinit var windowManager: WindowManager
    private var controller: FloatingOverlayController? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Stealth Trigger Bubble untuk Halaman PG Ujian (Tanpa Input/Keyboard)
    private var triggerBubbleView: View? = null
    private var triggerBubbleParams: WindowManager.LayoutParams? = null
    private var isKeyboardOpen: Boolean = false
    private var isAutoSolveRunning: Boolean = false
    private var isReceiverRegistered: Boolean = false

    private val autoSolveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AutoScannerService.ACTION_AUTO_SOLVE_UPDATE) {
                val running = intent.getBooleanExtra(AutoScannerService.EXTRA_IS_RUNNING, false)
                isAutoSolveRunning = running
                updateTriggerBubbleUi(running)
            }
        }
    }

    override val hostContext: Context
        get() = this

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        stopService(Intent(this, FloatingMenuService::class.java))

        controller?.destroy()
        controller = FloatingOverlayController(this).apply {
            initAllViews()
            if (Prefs(this@OverlayAccessibilityService).floatingEnabled) {
                showBubble()
            }
        }

        registerAutoSolveReceiver()
        showTriggerBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
    }

    override fun createLayoutParams(
        width: Int,
        height: Int,
        gravity: Int,
        x: Int,
        y: Int
    ): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            this.x = x
            this.y = y
        }
    }

    override fun addOverlayView(view: View, params: WindowManager.LayoutParams) {
        if (!::windowManager.isInitialized) return
        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            Log.e("OverlayService", "Gagal menambahkan view overlay", e)
        }
    }

    override fun updateOverlayView(view: View, params: WindowManager.LayoutParams) {
        if (!::windowManager.isInitialized) return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    override fun removeOverlayView(view: View) {
        if (!::windowManager.isInitialized) return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    fun showFloatingBubble() {
        runOnMain {
            controller?.showBubble()
        }
    }

    fun hideFloatingOverlay() {
        runOnMain {
            controller?.hideAll()
        }
    }

    fun dispatchAction(action: String?, query: String? = null, solution: String? = null) {
        runOnMain {
            controller?.handleAction(action, query, solution)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    // =========================================================================
    // Stealth Trigger Bubble untuk Halaman PG Ujian (Tanpa Input/Keyboard)
    // =========================================================================
    fun showTriggerBubble() {
        runOnMain {
            if (isTriggerBubbleActive && triggerBubbleView == null) {
                // Sudah ada instance lain yang aktif
                return@runOnMain
            }
            if (triggerBubbleView != null) {
                updateTriggerBubbleUi(isAutoSolveRunning)
                return@runOnMain
            }
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@runOnMain
            val density = resources.displayMetrics.density
            val sizePx = (20 * density).toInt().coerceAtLeast(1)

            val bubble = View(this).apply {
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                }
                background = bg
                alpha = 0.15f
                isClickable = true
                isFocusable = false
            }

            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                x = 0
                y = 0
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
                wm.addView(bubble, params)
                triggerBubbleView = bubble
                triggerBubbleParams = params
                isTriggerBubbleActive = true
                updateTriggerBubbleUi(isAutoSolveRunning)
            } catch (e: Exception) {
                Log.e("OverlayService", "Gagal menambahkan Trigger Bubble", e)
            }
        }
    }

    fun hideTriggerBubble() {
        runOnMain {
            triggerBubbleView?.let { view ->
                val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
                try {
                    wm?.removeView(view)
                } catch (_: Exception) {
                }
            }
            triggerBubbleView = null
            triggerBubbleParams = null
            isTriggerBubbleActive = false
        }
    }

    private fun handleTriggerBubbleClick() {
        val scanner = AutoScannerService.instance
        if (scanner != null) {
            if (!scanner.isContinuousRunning) {
                scanner.startAutoSolveLoop()
                updateTriggerBubbleUi(isRunning = true)
            } else {
                scanner.stopAutoSolveLoop()
                updateTriggerBubbleUi(isRunning = false)
            }
        } else {
            val intent = Intent(AutoScannerService.ACTION_DEBUG_START_AUTO_SOLVE)
            sendBroadcast(intent)
            updateTriggerBubbleUi(isRunning = true)
        }
    }

    fun updateTriggerBubbleUi(isRunning: Boolean) {
        runOnMain {
            val view = triggerBubbleView ?: return@runOnMain
            if (isKeyboardOpen) {
                view.visibility = View.GONE
                return@runOnMain
            }
            val bg = view.background as? GradientDrawable
            if (isRunning) {
                // Indikasi Auto-Solve berjalan: hijau redup (alpha 0.25f)
                view.visibility = View.VISIBLE
                bg?.setColor(Color.parseColor("#00E676"))
                view.alpha = 0.25f
            } else {
                // Kondisi idle / siap klik: transparan 15% (alpha 0.15f)
                view.visibility = View.VISIBLE
                bg?.setColor(Color.WHITE)
                view.alpha = 0.15f
            }
        }
    }

    fun setKeyboardOpen(isOpen: Boolean) {
        runOnMain {
            isKeyboardOpen = isOpen
            updateTriggerBubbleUi(isAutoSolveRunning)
        }
    }

    private fun registerAutoSolveReceiver() {
        if (!isReceiverRegistered) {
            try {
                ContextCompat.registerReceiver(
                    this,
                    autoSolveReceiver,
                    IntentFilter(AutoScannerService.ACTION_AUTO_SOLVE_UPDATE),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                isReceiverRegistered = true
            } catch (_: Exception) {
            }
        }
    }

    private fun unregisterAutoSolveReceiver() {
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(autoSolveReceiver)
            } catch (_: Exception) {
            } finally {
                isReceiverRegistered = false
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupOverlay()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupOverlay()
        super.onDestroy()
    }

    private fun cleanupOverlay() {
        mainHandler.removeCallbacksAndMessages(null)
        unregisterAutoSolveReceiver()
        hideTriggerBubble()
        controller?.destroy()
        controller = null
        if (instance === this) {
            instance = null
        }
    }
}
