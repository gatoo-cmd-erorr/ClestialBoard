package com.clestial.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Animasi Splash Screen gaya Matrix/ASCII cyber dengan partikel karakter jatuh
 * dan logo "Clestial" bercahaya ungu di tengah layar.
 */
class MatrixAsciiSplashView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Particle(
        var xRatio: Float,
        var yPx: Float,
        var speedPxPerSec: Float,
        var textSizeSp: Float,
        var glyph: String,
        var baseAlpha: Int,
        var phase: Float,
        var isAccent: Boolean,
        var isBoxIcon: Boolean
    )

    private val glyphs = arrayOf(
        "0", "1", "░", "▒", "▓", "<>", "[]", "{}", "::", "//", "*", "+", "#", "◈", "⌘", "⌖"
    )

    private val particles = ArrayList<Particle>()
    private var animator: ValueAnimator? = null
    private var startTimeNs: Long = 0L
    private var lastFrameNs: Long = 0L
    private var elapsedSec: Float = 0f

    private val bgColor = Color.parseColor("#0E0B12")
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D1A3FF")
        alpha = 65
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4E8FF")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }

    init {
        val rnd = Random(2026)
        for (i in 0 until 64) {
            particles.add(
                Particle(
                    xRatio = rnd.nextFloat(),
                    yPx = -rnd.nextFloat() * 1600f,
                    speedPxPerSec = dp(32f + rnd.nextFloat() * 78f),
                    textSizeSp = 8f + rnd.nextFloat() * 5.5f,
                    glyph = glyphs[rnd.nextInt(glyphs.size)],
                    baseAlpha = 45 + rnd.nextInt(145),
                    phase = rnd.nextFloat() * 6.28f,
                    isAccent = rnd.nextFloat() < 0.45f,
                    isBoxIcon = rnd.nextFloat() < 0.28f
                )
            )
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && particles.all { it.yPx <= 0f }) {
            val rnd = Random(2026)
            for (p in particles) {
                p.yPx = rnd.nextFloat() * h
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startTimeNs = System.nanoTime()
        lastFrameNs = startTimeNs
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
        canvas.drawColor(bgColor)

        val nowNs = System.nanoTime()
        val dt = ((nowNs - lastFrameNs).coerceIn(0L, 64_000_000L)) / 1_000_000_000f
        lastFrameNs = nowNs
        elapsedSec = (nowNs - startTimeNs) / 1_000_000_000f

        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)

        // 1. Render falling ASCII & micro pixel terminal icons
        for (p in particles) {
            p.yPx += p.speedPxPerSec * dt
            if (p.yPx > h + dp(24f)) {
                p.yPx = -dp(18f)
            }
            val x = p.xRatio * w + sin((elapsedSec * 1.4f + p.phase).toDouble()).toFloat() * dp(4f)
            val twinkle = 0.55f + 0.45f * sin((elapsedSec * 3.1f + p.phase).toDouble()).toFloat()
            val alpha = (p.baseAlpha * twinkle).toInt().coerceIn(20, 210)
            val color = if (p.isAccent) Color.parseColor("#D1A3FF") else Color.parseColor("#D8D4E2")

            if (p.isBoxIcon) {
                boxPaint.color = color
                boxPaint.alpha = alpha
                val half = dp(p.textSizeSp * 0.42f)
                canvas.drawRect(x - half, p.yPx - half, x + half, p.yPx + half, boxPaint)
                canvas.drawPoint(x, p.yPx, boxPaint)
            } else {
                particlePaint.color = color
                particlePaint.alpha = alpha
                particlePaint.textSize = sp(p.textSizeSp)
                canvas.drawText(p.glyph, x, p.yPx, particlePaint)
            }
        }

        // 2. Render glowing centered "Clestial" brand logo
        val fadeProgress = (elapsedSec / 0.65f).coerceIn(0f, 1f)
        val easeOut = 1f - (1f - fadeProgress) * (1f - fadeProgress)
        val scale = 0.86f + 0.14f * easeOut
        val logoAlpha = (255 * easeOut).toInt().coerceIn(0, 255)
        val glowPulse = 0.75f + 0.25f * cos((elapsedSec * 3.5f).toDouble()).toFloat()

        val cx = w / 2f
        val cy = h / 2f

        canvas.save()
        canvas.scale(scale, scale, cx, cy)

        titlePaint.textSize = sp(38f)
        glowPaint.textSize = sp(38f)
        titlePaint.setShadowLayer(dp(16f) * glowPulse, 0f, 0f, Color.parseColor("#D1A3FF"))
        titlePaint.alpha = logoAlpha

        val fm = titlePaint.fontMetrics
        val baselineY = cy - (fm.ascent + fm.descent) / 2f

        glowPaint.alpha = (85 * easeOut * glowPulse).toInt()
        canvas.drawText("Clestial", cx, baselineY, glowPaint)
        canvas.drawText("Clestial", cx, baselineY, titlePaint)
        canvas.restore()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity
}
