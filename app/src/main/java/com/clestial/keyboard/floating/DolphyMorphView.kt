package com.clestial.keyboard.floating

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * Animasi tombol VPN / Auto-Solve bergaya Dolphy Material Expressive:
 * dimulai sebagai lingkaran gerigi 12-lobe (#E8CFFF) dan saat aktif berubah bentuk
 * secara mulus (gerigi -> heptagon -> pentagon -> heksagon -> clover 4 -> oval -> gerigi)
 * sambil berputar perlahan dengan halo ungu gelap di belakangnya.
 */
class DolphyMorphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class MorphShape(
        val lobes: Int,
        val amp: Float,
        val secondAmp: Float
    )

    private val shapes = arrayOf(
        MorphShape(12, 0.068f, 0.0f),    // Lingkaran gerigi 12-lobe (idle)
        MorphShape(8, 0.095f, 0.01f),    // Gerigi / bunga 8-lobe
        MorphShape(5, 0.088f, -0.015f),  // Pentagon membulat
        MorphShape(6, 0.082f, 0.01f),    // Heksagon / bunga 6-lobe
        MorphShape(4, 0.145f, 0.02f),    // Clover / squircle 4-lobe
        MorphShape(2, 0.105f, -0.02f)    // Oval lembut sebelum kembali ke gerigi
    )

    private val blobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E8CFFF")
    }

    private val blobStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.4f
        color = Color.parseColor("#F5E8FF")
    }

    private val haloFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#243A2C45")
    }

    private val haloStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.2f
        color = Color.parseColor("#44D1A3FF")
    }

    private val blobPath = Path()
    private val sampleCount = 180
    private val sampleXs = FloatArray(sampleCount)
    private val sampleYs = FloatArray(sampleCount)

    private var animator: ValueAnimator? = null
    private var shapeProgress = 0f
    private var rotationRad = 0f

    fun startMorphAnimation() {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, shapes.size.toFloat()).apply {
            duration = 6000L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val value = anim.animatedValue as Float
                shapeProgress = value
                rotationRad = (value / shapes.size.toFloat()) * (2f * PI.toFloat())
                val tCol = 0.5f + 0.5f * sin(value * 1.4)
                val r = (232f * (1f - tCol) + 209f * tCol).toInt()
                val g = (207f * (1f - tCol) + 163f * tCol).toInt()
                blobPaint.color = Color.rgb(r, g, 255)
                invalidate()
            }
            start()
        }
    }

    fun stopMorphAnimation() {
        animator?.cancel()
        animator = null
        shapeProgress = 0f
        rotationRad = 0f
        blobPaint.color = Color.parseColor("#E8CFFF")
        invalidate()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxHalf = min(w, h) * 0.5f

        // Halo luar tipis ala UI Dolphy VPN
        val haloRadius = maxHalf * 0.94f
        canvas.drawCircle(cx, cy, haloRadius, haloFillPaint)
        canvas.drawCircle(cx, cy, haloRadius, haloStrokePaint)

        // Evaluasi bentuk polar & interpolasi antar bentuk gerigi/polygon
        val n = shapes.size
        val idx0 = ((floor(shapeProgress.toDouble()).toInt()) % n + n) % n
        val idx1 = (idx0 + 1) % n
        val rawFrac = (shapeProgress - floor(shapeProgress.toDouble()).toFloat()).coerceIn(0f, 1f)
        val frac = rawFrac * rawFrac * (3f - 2f * rawFrac)

        val s0 = shapes[idx0]
        val s1 = shapes[idx1]
        val baseRadius = maxHalf * 0.65f

        for (i in 0 until sampleCount) {
            val theta = (2.0 * PI * i / sampleCount).toFloat()
            val r0 = 1f + s0.amp * cos(s0.lobes * theta) + s0.secondAmp * cos(2 * s0.lobes * theta)
            val r1 = 1f + s1.amp * cos(s1.lobes * theta) + s1.secondAmp * cos(2 * s1.lobes * theta)
            val rad = baseRadius * ((1f - frac) * r0 + frac * r1)
            val angle = theta + rotationRad
            sampleXs[i] = cx + rad * cos(angle)
            sampleYs[i] = cy + rad * sin(angle)
        }

        blobPath.reset()
        val startMidX = (sampleXs[sampleCount - 1] + sampleXs[0]) * 0.5f
        val startMidY = (sampleYs[sampleCount - 1] + sampleYs[0]) * 0.5f
        blobPath.moveTo(startMidX, startMidY)
        for (i in 0 until sampleCount) {
            val next = (i + 1) % sampleCount
            val midX = (sampleXs[i] + sampleXs[next]) * 0.5f
            val midY = (sampleYs[i] + sampleYs[next]) * 0.5f
            blobPath.quadTo(sampleXs[i], sampleYs[i], midX, midY)
        }
        blobPath.close()

        canvas.drawPath(blobPath, blobPaint)
        canvas.drawPath(blobPath, blobStrokePaint)
    }
}
