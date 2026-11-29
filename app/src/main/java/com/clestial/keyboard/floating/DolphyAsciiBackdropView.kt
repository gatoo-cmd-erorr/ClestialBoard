package com.clestial.keyboard.floating

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin
import kotlin.random.Random

/**
 * Latar belakang gelap bergaya Matrix/ASCII dengan siluet "Dolphy ASCII" gelap
 * di belakang tombol VPN morphing ungu pada layar aktivasi Auto-Solve.
 */
class DolphyAsciiBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Particle(
        var xRatio: Float,
        var yPx: Float,
        var speedPx: Float,
        var textSizeSp: Float,
        var glyph: String,
        var alpha: Int,
        var phase: Float
    )

    private val asciiDolphy = arrayOf(
        "    +#+++++#+::",
        "  +##++++: :####",
        " ++      +##:+++#",
        "++       +#:+ ++++",
        "#    :++++++:+:++#:",
        "+   +#++## :+::++:+",
        "   +++##:++ +++:  ++#+++",
        "   ++####+#  : :+++:   ++",
        "   #+####+# :+++     :+++",
        "  :#+####+#++:     :++  +",
        "  +#+#+:         :++   ++",
        "  +##+          ++    :#",
        "   ++:   +   :++     +#",
        "          ++++      #+",
        "                  +#:",
        "                 :#",
        "                  +"
    )

    private val glyphs = arrayOf("0", "1", "#", "+", ":", "/", "<>", "{}", "*")
    private val particles = ArrayList<Particle>()
    private var animator: ValueAnimator? = null
    private var lastNs = 0L
    private var elapsedSec = 0f

    private val dolphyShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = Color.parseColor("#08060B")
        alpha = 215
    }

    private val dolphyAsciiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = Color.parseColor("#3A2C48")
        alpha = 175
    }

    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }

    init {
        val rnd = Random(1337)
        for (i in 0 until 42) {
            particles.add(
                Particle(
                    xRatio = rnd.nextFloat(),
                    yPx = -rnd.nextFloat() * 1400f,
                    speedPx = dp(24f + rnd.nextFloat() * 48f),
                    textSizeSp = 8.5f + rnd.nextFloat() * 4f,
                    glyph = glyphs[rnd.nextInt(glyphs.size)],
                    alpha = 28 + rnd.nextInt(60),
                    phase = rnd.nextFloat() * 6.28f
                )
            )
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && particles.all { it.yPx <= 0f }) {
            val rnd = Random(1337)
            for (p in particles) {
                p.yPx = rnd.nextFloat() * h
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastNs = System.nanoTime()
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

        val nowNs = System.nanoTime()
        val dt = ((nowNs - lastNs).coerceIn(0L, 64_000_000L)) / 1_000_000_000f
        lastNs = nowNs
        elapsedSec += dt

        // 1. Partikel ASCII cyber redup melayang di latar
        for (p in particles) {
            p.yPx += p.speedPx * dt
            if (p.yPx > h + dp(20f)) p.yPx = -dp(16f)
            val x = p.xRatio * w + sin((elapsedSec + p.phase).toDouble()).toFloat() * dp(3f)
            particlePaint.color = Color.parseColor("#2A2136")
            particlePaint.alpha = p.alpha
            particlePaint.textSize = sp(p.textSizeSp)
            canvas.drawText(p.glyph, x, p.yPx, particlePaint)
        }

        // 2. Gambar Dolphy ASCII hitam/gelap subtil tepat di belakang area atas-tengah tombol VPN
        val textSz = (w / 32f).coerceIn(sp(9f), sp(13.5f))
        dolphyAsciiPaint.textSize = textSz
        dolphyShadowPaint.textSize = textSz
        val lineH = textSz * 1.15f
        val artW = dolphyAsciiPaint.measureText("   #+####+# :+++     :+++ ")
        val startX = (w - artW) * 0.5f
        val startY = h * 0.13f + sin((elapsedSec * 1.3f).toDouble()).toFloat() * dp(3f)

        for (i in asciiDolphy.indices) {
            val y = startY + i * lineH
            val row = asciiDolphy[i]
            canvas.drawText(row, startX + dp(1.2f), y + dp(1.2f), dolphyShadowPaint)
            canvas.drawText(row, startX, y, dolphyAsciiPaint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity
}
