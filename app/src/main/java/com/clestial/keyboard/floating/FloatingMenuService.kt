package com.clestial.keyboard.floating

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.clestial.keyboard.ClestialIME
import com.clestial.keyboard.Prefs
import com.clestial.keyboard.R

class FloatingMenuService : Service(), OverlayWindowHost {

    companion object {
        private const val CHANNEL_ID = "clestial_floating_overlay_channel"
        private const val NOTIF_ID = 4902

        @Volatile
        var instance: FloatingMenuService? = null
            private set
    }

    private lateinit var windowManager: WindowManager
    private var controller: FloatingOverlayController? = null

    override val hostContext: Context
        get() = this

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureForeground()
        if (OverlayAccessibilityService.isRunning) {
            stopSelf()
            return
        }
        windowManager = applicationContext.getSystemService(WINDOW_SERVICE) as WindowManager
        controller = FloatingOverlayController(this).apply {
            initAllViews()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        if (OverlayAccessibilityService.isRunning) {
            stopSelf()
            return START_NOT_STICKY
        }
        val activeController = controller ?: FloatingOverlayController(this).also {
            controller = it
            it.initAllViews()
        }
        val action = intent?.action
        if (action == null) {
            if (Prefs(this).floatingEnabled) {
                activeController.showBubble()
            }
        } else {
            activeController.handleAction(
                action = action,
                query = intent.getStringExtra(FloatingMenuManager.EXTRA_QUERY),
                solution = intent.getStringExtra(FloatingMenuManager.EXTRA_SOLUTION)
            )
        }
        return START_STICKY
    }

    override fun createLayoutParams(
        width: Int,
        height: Int,
        gravity: Int,
        x: Int,
        y: Int
    ): WindowManager.LayoutParams {
        val imeToken = ClestialIME.instance?.window?.window?.attributes?.token
        val overlayType = if (imeToken != null) {
            WindowManager.LayoutParams.TYPE_INPUT_METHOD
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            width,
            height,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (imeToken != null) {
                token = imeToken
            }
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

    private fun ensureForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Asisten Melayang Clestial",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ClestialKeyboard")
            .setContentText("Asisten melayang aktif")
            .setSmallIcon(R.drawable.ic_kb_ai)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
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

    fun setKeyboardOpen(isOpen: Boolean) {
        if (isOpen) {
            controller?.hideBubble()
        } else {
            if (Prefs(this).floatingEnabled) {
                controller?.showBubble()
            }
        }
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        controller?.destroy()
        controller = null
        super.onDestroy()
    }
}
