package com.clestial.keyboard.floating

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/**
 * Stub non-aktif: MediaProjection telah dihapus total.
 * Seluruh tangkapan layar menggunakan Silent Screenshot AccessibilityService (Android 11+).
 */
class ScreenCaptureActivity : Activity() {

    companion object {
        const val EXTRA_CROP_X = "crop_x"
        const val EXTRA_CROP_Y = "crop_y"
        const val EXTRA_CROP_W = "crop_w"
        const val EXTRA_CROP_H = "crop_h"
        const val EXTRA_FULLSCREEN_AI_CHAT = "fullscreen_ai_chat"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Toast.makeText(
            this,
            "MediaProjection dinonaktifkan. Gunakan Silent Screenshot Aksesibilitas (Android 11+).",
            Toast.LENGTH_SHORT
        ).show()
        finish()
    }
}
