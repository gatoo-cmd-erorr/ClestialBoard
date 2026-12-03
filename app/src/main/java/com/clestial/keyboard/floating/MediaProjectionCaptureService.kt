package com.clestial.keyboard.floating

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Layanan non-aktif: MediaProjection telah dihapus total.
 */
class MediaProjectionCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_CROP_X = "crop_x"
        const val EXTRA_CROP_Y = "crop_y"
        const val EXTRA_CROP_W = "crop_w"
        const val EXTRA_CROP_H = "crop_h"
        const val EXTRA_FULLSCREEN_AI_CHAT = "fullscreen_ai_chat"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf()
        return START_NOT_STICKY
    }
}
