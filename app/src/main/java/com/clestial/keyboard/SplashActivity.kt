package com.clestial.keyboard

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity

/**
 * Layar pembuka animasi Matrix/ASCII bertuliskan "Clestial" sebelum masuk ke LicenseActivity / MainActivity.
 */
class SplashActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var navigated = false

    private val proceedRunnable = Runnable {
        navigateNext()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        applySystemBars()

        findViewById<View>(R.id.splashRoot).setOnClickListener {
            navigateNext()
        }

        handler.postDelayed(proceedRunnable, 1900L)
    }

    private fun navigateNext() {
        if (navigated) return
        navigated = true
        handler.removeCallbacks(proceedRunnable)
        startActivity(Intent(this, LicenseActivity::class.java))
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacks(proceedRunnable)
        super.onDestroy()
    }
}
