package com.clestial.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Poster Video Animasi Prosedural ASCII & Pixel Art gaya Dolphy / Flipper Zero.
 * Menampilkan maskot pixel dolphin cyber di kiri, radar berputar, equalizer fader bergerak,
 * serta gelombang osiloskop & ticker ASCII live tanpa memerlukan file .mp4 eksternal.
 */
class CyberAsciiBannerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var animator: ValueAnimator? = null
    private var startNs: Long = 0L
    private var tSec: Float = 0f

    private val clipPath = Path()
    private val rect = RectF()
    private var bgGradient: LinearGradient? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scanPaint = Paint().apply {
        color = Color.parseColor("#18000000")
        strokeWidth = 1.5f
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        color = Color.parseColor("#140F1C")
    }
    private val outerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = Color.parseColor("#3A2C45")
    }
    private val inkPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#140F1C")
        isAntiAlias = false
    }
    private val highlightPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#EAD7FF")
        isAntiAlias = false
    }
    private val neonEyePaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#00FF88")
        isAntiAlias = false
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#140F1C")
    }
    private val asciiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = Color.parseColor("#140F1C")
        textSize = sp(9.5f)
    }

    // Sprite 22x16 pixel cyber dolphin (menghadap kanan) gaya Flipper / Dolphy
    // '.' = transparan, '#' = pixel gelap #140F1C, '+' = highlight #EAD7FF, 'E' = mata cyber LED
    private val mascotSprite = arrayOf(
        "..........####........",
        ".........######.......",
        "........###++###......",
        "......####++++####....",
        "....######++++######..",
        "...######+EEE+#######.",
        "..#######+EEE+########",
        ".########++++#########",
        ".####################.",
        ".######++###########..",
        "..#####++########.....",
        "...####++#####........",
        "....#########.........",
        "...###....###.........",
        "..##........##........",
        "......................"
    )

    private val asciiFrames = arrayOf(
        "> CLESTIAL.OS // 010110 [OK]",
        "> NEURAL_AI   // LINK_READY ",
        "> ASCII_CORE  // PULSE_SYNC ",
        "> SHIELD_PROT // INTEGRITY✓ "
    )

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        bgGradient = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            Color.parseColor("#D1A3FF"),
            Color.parseColor("#A774DA"),
            Shader.TileMode.CLAMP
        )
        bgPaint.shader = bgGradient
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startNs = System.nanoTime()
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        tSec = (System.nanoTime() - startNs) / 1_000_000_000f

        val radius = dp(16f)
        rect.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)

        // 1. Pastel Cyber Lavender Base + Scanlines tipis
        canvas.drawRect(rect, bgPaint)
        var sy = 0f
        val scanStep = dp(4f)
        while (sy < h) {
            canvas.drawLine(0f, sy, w, sy, scanPaint)
            sy += scanStep
        }

        val pad = dp(10f)
        val midX = w * 0.46f
        val topHudH = h * 0.50f

        // Garis pembatas panel gaya terminal retro
        strokePaint.strokeWidth = dp(1.5f)
        canvas.drawLine(midX, 0f, midX, h, strokePaint)
        canvas.drawLine(midX, topHudH, w, topHudH, strokePaint)

        // 2. KIRI: Maskot Pixel Cyber Dolphin + Partikel ASCII Melayang
        val bobY = sin((tSec * 2.8f).toDouble()).toFloat() * dp(3f)
        val rows = mascotSprite.size
        val cols = mascotSprite[0].length
        val pixelSize = ((midX - pad * 2f) / cols).coerceAtMost((h * 0.72f) / rows)
        val spriteW = cols * pixelSize
        val spriteH = rows * pixelSize
        val startX = (midX - spriteW) * 0.5f
        val startY = (h - spriteH) * 0.45f + bobY

        val eyeGlowOn = ((tSec * 2f).toInt() % 5) != 0
        for (r in 0 until rows) {
            val rowStr = mascotSprite[r]
            for (c in 0 until cols) {
                val ch = rowStr[c]
                if (ch == '.') continue
                val px = startX + c * pixelSize
                val py = startY + r * pixelSize
                val p = when (ch) {
                    '+' -> highlightPaint
                    'E' -> if (eyeGlowOn) neonEyePaint else highlightPaint
                    else -> inkPaint
                }
                canvas.drawRect(px, py, px + pixelSize + 0.5f, py + pixelSize + 0.5f, p)
            }
        }

        // Partikel ASCII kecil berdenyut di sekitar maskot
        val sparks = arrayOf("*", "+", "·", "0", "1")
        asciiPaint.alpha = 185
        for (i in 0 until 5) {
            val sx = pad + ((i * 37 + (tSec * 14f).toInt()) % (midX - pad * 2f).toInt().coerceAtLeast(10))
            val sySpark = dp(18f) + ((i * 23 + (tSec * 10f).toInt()) % (h * 0.65f).toInt().coerceAtLeast(10))
            canvas.drawText(sparks[i], sx, sySpark, asciiPaint)
        }
        asciiPaint.alpha = 255

        // 3. KANAN-ATAS KIRI: Disc Radar Berputar
        val radarAreaW = (w - midX) * 0.46f
        val radarCx = midX + radarAreaW * 0.5f
        val radarCy = topHudH * 0.5f
        val radarR = (minOf(radarAreaW, topHudH) * 0.34f).coerceAtLeast(dp(12f))

        canvas.drawLine(midX + radarAreaW, 0f, midX + radarAreaW, topHudH, strokePaint)
        strokePaint.strokeWidth = dp(1.8f)
        canvas.drawCircle(radarCx, radarCy, radarR, strokePaint)
        canvas.drawCircle(radarCx, radarCy, radarR * 0.36f, strokePaint)

        val sweepAngle = tSec * 3.2f
        val rxEnd = radarCx + cos(sweepAngle.toDouble()).toFloat() * radarR * 0.9f
        val ryEnd = radarCy + sin(sweepAngle.toDouble()).toFloat() * radarR * 0.9f
        canvas.drawLine(radarCx, radarCy, rxEnd, ryEnd, strokePaint)

        // 4. KANAN-ATAS KANAN: 4 Slider Fader Vertikal Animasi
        val faderStartX = midX + radarAreaW + dp(12f)
        val faderAreaW = (w - faderStartX - dp(12f)).coerceAtLeast(dp(20f))
        val trackTop = dp(12f)
        val trackBottom = topHudH - dp(12f)
        val trackSpan = (trackBottom - trackTop).coerceAtLeast(dp(10f))
        val faderCount = 4
        val faderStepX = faderAreaW / (faderCount - 1).coerceAtLeast(1)

        for (i in 0 until faderCount) {
            val fx = faderStartX + i * faderStepX
            strokePaint.strokeWidth = dp(1.5f)
            canvas.drawLine(fx, trackTop, fx, trackBottom, strokePaint)

            val norm = 0.5f + 0.42f * sin((tSec * (2.1f + i * 0.55f) + i * 1.4f).toDouble()).toFloat()
            val knobY = trackTop + norm * trackSpan
            val kw = dp(5.5f)
            val kh = dp(3.5f)
            canvas.drawRect(fx - kw, knobY - kh, fx + kw, knobY + kh, inkPaint)
        }

        // 5. KANAN-BAWAH: Gelombang Osiloskop + Stream ASCII Live
        val waveLeft = midX + dp(10f)
        val waveRight = w - dp(10f)
        val waveCy = topHudH + (h - topHudH) * 0.43f
        val waveAmp = (h - topHudH) * 0.22f
        val waveWidth = (waveRight - waveLeft).coerceAtLeast(dp(16f))

        val wavePath = Path()
        val steps = 36
        for (i in 0..steps) {
            val frac = i / steps.toFloat()
            val x = waveLeft + frac * waveWidth
            val y = waveCy + sin((frac * 3.0 * PI * 2.0) - (tSec * 4.5f)).toFloat() * waveAmp
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        canvas.drawPath(wavePath, wavePaint)

        // Bar status ASCII di paling bawah banner
        val frameIdx = ((tSec / 1.8f).toInt()) % asciiFrames.size
        val asciiLine = asciiFrames[frameIdx]
        canvas.drawText(asciiLine, waveLeft, h - dp(8f), asciiPaint)
        canvas.drawText("ASCII.VID", pad, h - dp(8f), asciiPaint)

        canvas.restore()

        // Outer border
        rect.inset(dp(0.8f), dp(0.8f))
        canvas.drawRoundRect(rect, radius, radius, outerBorderPaint)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity
}
