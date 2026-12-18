package com.vasant.cab

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Dual-ring neon cyan/emerald radar spinner with an orbiting spark and breathing core dot.
 */
class NeonOrbitLoaderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(46, 56, 189, 248)
    }
    private val outerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#22D3EE")
    }
    private val innerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#3B82F6")
    }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#5CF29B")
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#38BDF8")
    }

    private val outerRect = RectF()
    private val innerRect = RectF()
    private var phase = 0f
    private var animator: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        stopAnim()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimation()
    }

    private fun syncAnimation() {
        if (isAttachedToWindow && visibility == VISIBLE && isShown) {
            if (animator == null) {
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1_150L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            stopAnim()
        }
    }

    private fun stopAnim() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom).toFloat()
        if (size <= 4f) return
        val cx = paddingLeft + (width - paddingLeft - paddingRight) / 2f
        val cy = paddingTop + (height - paddingTop - paddingBottom) / 2f
        val radius = size * 0.42f
        val stroke = (size * 0.11f).coerceIn(2.5f, 8f)

        trackPaint.strokeWidth = stroke
        outerArcPaint.strokeWidth = stroke
        innerArcPaint.strokeWidth = stroke * 0.72f

        canvas.drawCircle(cx, cy, radius, trackPaint)

        outerRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        val innerR = radius * 0.64f
        innerRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)

        val sweepAngle = phase * 360f
        canvas.drawArc(outerRect, sweepAngle, 128f, false, outerArcPaint)
        canvas.drawArc(outerRect, sweepAngle + 180f, 76f, false, sparkPaint.apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke * 0.85f
            strokeCap = Paint.Cap.ROUND
            alpha = 200
        })

        canvas.drawArc(innerRect, -sweepAngle * 1.4f, 145f, false, innerArcPaint)

        val rad = Math.toRadians((sweepAngle + 128f).toDouble())
        val dotX = cx + (cos(rad) * radius).toFloat()
        val dotY = cy + (sin(rad) * radius).toFloat()
        sparkPaint.style = Paint.Style.FILL
        sparkPaint.alpha = 255
        canvas.drawCircle(dotX, dotY, stroke * 0.65f, sparkPaint)

        val pulse = 0.55f + 0.45f * sin(phase * Math.PI * 2.0).toFloat()
        corePaint.alpha = (130 + 115 * pulse).toInt().coerceIn(80, 255)
        canvas.drawCircle(cx, cy, stroke * (0.55f + 0.3f * pulse), corePaint)
    }
}

/**
 * Sleek full-width horizontal neon comet ribbon for page/sync loading bars.
 */
class NeonProgressRibbonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(42, 15, 23, 42)
    }
    private val cometPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var phase = 0f
    private var animator: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        stopAnim()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimation()
    }

    private fun syncAnimation() {
        if (isAttachedToWindow && visibility == VISIBLE && isShown) {
            if (animator == null) {
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1_250L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            stopAnim()
        }
    }

    private fun stopAnim() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 1f) return
        val r = h / 2f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)

        val bandW = w * 0.42f
        val startX = -bandW + phase * (w + bandW)
        val endX = startX + bandW
        cometPaint.shader = LinearGradient(
            startX, 0f, endX, 0f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.parseColor("#3B82F6"),
                Color.parseColor("#22D3EE"),
                Color.parseColor("#5CF29B"),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.25f, 0.55f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )
        rect.set(startX.coerceAtLeast(0f), 0f, endX.coerceAtMost(w), h)
        if (rect.width() > 1f) {
            canvas.drawRoundRect(rect, r, r, cometPaint)
            glowPaint.color = Color.argb(180, 92, 242, 155)
            val headX = endX.coerceIn(0f, w)
            canvas.drawCircle(headX - r, h / 2f, r * 0.9f, glowPaint)
        }
    }
}
