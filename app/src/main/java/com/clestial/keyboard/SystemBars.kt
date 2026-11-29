package com.clestial.keyboard

import android.content.Intent
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat

/**
 * Menyesuaikan warna ikon status bar dan navigation bar agar selalu jelas
 * di atas tema gelap Dolphy Obsidian (#121016).
 */
fun AppCompatActivity.applySystemBars() {
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.isAppearanceLightStatusBars = false
    controller.isAppearanceLightNavigationBars = false
}

/**
 * Memuat animasi WebP Flipper Zero ke ImageView agar berjalan looping tanpa henti
 * di API 28+ (AnimatedImageDrawable) dengan fallback aman untuk API 26-27.
 */
fun loadLoopingWebp(
    imageView: ImageView,
    @DrawableRes resId: Int,
    startNow: Boolean = true
) {
    val current = imageView.drawable
    if (current is Animatable) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && current is AnimatedImageDrawable) {
            current.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
        }
        if (startNow) current.start() else current.stop()
        return
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        try {
            val source = ImageDecoder.createSource(imageView.context.resources, resId)
            val decoded = ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            imageView.setImageDrawable(decoded)
            if (decoded is AnimatedImageDrawable) {
                decoded.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                if (startNow) decoded.start() else decoded.stop()
            }
            return
        } catch (_: Exception) {
        }
    }
    imageView.setImageResource(resId)
}

/**
 * Memasang trigger rahasia 7x tap dalam 3 detik untuk membuka Hidden Admin Panel.
 */
fun View.attachAdminSecretTap(showCountdownToast: Boolean = true) {
    var tapCount = 0
    var firstTapTime = 0L
    setOnClickListener {
        val now = System.currentTimeMillis()
        if (now - firstTapTime > 3000L) {
            tapCount = 1
            firstTapTime = now
        } else {
            tapCount++
        }
        if (showCountdownToast && tapCount in 4..6) {
            Toast.makeText(context, "${7 - tapCount} langkah lagi menuju mode Admin", Toast.LENGTH_SHORT).show()
        } else if (tapCount >= 7) {
            tapCount = 0
            firstTapTime = 0L
            Toast.makeText(context, "Akses Admin Terbuka!", Toast.LENGTH_SHORT).show()
            context.startActivity(Intent(context, AdminPanelActivity::class.java))
        }
    }
}
