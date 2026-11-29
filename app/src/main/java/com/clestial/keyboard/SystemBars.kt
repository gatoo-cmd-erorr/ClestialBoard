package com.clestial.keyboard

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
