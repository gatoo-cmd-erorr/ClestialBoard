package com.clestial.keyboard

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MockExamActivity : AppCompatActivity() {

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rootLayout = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            loadUrl("file:///android_asset/mock_exam.html")
        }
        rootLayout.addView(webView)

        val dp = resources.displayMetrics.density
        val btnPinMode = Button(this).apply {
            text = "Pin Mode"
            textSize = 11f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = 8f * dp
            }
            val lp = FrameLayout.LayoutParams(
                (90f * dp).toInt(),
                (36f * dp).toInt()
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = (10f * dp).toInt()
                marginEnd = (12f * dp).toInt()
            }
            layoutParams = lp
            elevation = 16f * dp

            setOnClickListener {
                try {
                    startLockTask()
                    Toast.makeText(this@MockExamActivity, "Mode Semat Aktif (startLockTask)", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MockExamActivity, "Gagal Pin: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
        rootLayout.addView(btnPinMode)

        setContentView(rootLayout)
    }
}
