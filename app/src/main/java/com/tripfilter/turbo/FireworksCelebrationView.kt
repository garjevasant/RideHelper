package com.vasant.cab

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Lightweight 1.5s colorful fireworks + confetti celebration shown once after first registration.
 */
class FireworksCelebrationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Particle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        val size: Float,
        val color: Int,
        val isSpark: Boolean,
        var rot: Float,
        val vRot: Float
    )

    private val palette = intArrayOf(
        Color.parseColor("#FBBF24"),
        Color.parseColor("#22D3EE"),
        Color.parseColor("#F472B6"),
        Color.parseColor("#5CF29B"),
        Color.parseColor("#FB7185"),
        Color.parseColor("#A78BFA"),
        Color.parseColor("#FFFFFF")
    )

    private val particles = mutableListOf<Particle>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E60F172A")
    }
    private val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FBBF24")
    }

    private var animator: ValueAnimator? = null
    private var progress = 0f
    private var bannerText = ""
    private var ambientLoop = false

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun startAmbientLoop() {
        ambientLoop = true
        bannerText = ""
        visibility = VISIBLE
        if (animator?.isRunning == true) return
        post { spawnAmbientBurst() }
    }

    fun stopAmbientLoop() {
        ambientLoop = false
        animator?.cancel()
        animator = null
        particles.clear()
        visibility = GONE
    }

    private fun spawnAmbientBurst() {
        if (!ambientLoop || !isAttachedToWindow) return
        val w = width.toFloat().coerceAtLeast(320f)
        val h = height.toFloat().coerceAtLeast(220f)
        val dp = resources.displayMetrics.density
        particles.clear()
        val rng = Random(System.currentTimeMillis())
        val origins = listOf(
            w * (0.14f + rng.nextFloat() * 0.14f) to h * (0.18f + rng.nextFloat() * 0.18f),
            w * (0.44f + rng.nextFloat() * 0.12f) to h * (0.10f + rng.nextFloat() * 0.16f),
            w * (0.72f + rng.nextFloat() * 0.14f) to h * (0.18f + rng.nextFloat() * 0.18f)
        )
        origins.forEach { (ox, oy) ->
            repeat(20) { idx ->
                val angle = rng.nextFloat() * (2f * Math.PI.toFloat())
                val speed = (2.0f + rng.nextFloat() * 5.2f) * dp
                particles.add(
                    Particle(
                        x = ox,
                        y = oy,
                        vx = cos(angle) * speed,
                        vy = sin(angle) * speed - 1.4f * dp,
                        size = (if (idx % 2 == 0) 3.6f else 5.2f) * dp,
                        color = palette[rng.nextInt(palette.size)],
                        isSpark = idx % 2 == 0,
                        rot = rng.nextFloat() * 360f,
                        vRot = (rng.nextFloat() - 0.5f) * 14f
                    )
                )
            }
        }
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1750L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                progress = anim.animatedValue as Float
                val g = 0.14f * dp
                particles.forEach { p ->
                    p.x += p.vx
                    p.y += p.vy
                    p.vy += g
                    p.vx *= 0.985f
                    p.rot += p.vRot
                }
                invalidate()
                if (progress >= 0.99f && ambientLoop) {
                    postDelayed({ spawnAmbientBurst() }, 220L)
                }
            }
            start()
        }
    }

    fun startCelebration(message: String) {
        ambientLoop = false
        bannerText = message
        visibility = VISIBLE
        post {
            val w = width.toFloat().coerceAtLeast(360f)
            val h = height.toFloat().coerceAtLeast(640f)
            val dp = resources.displayMetrics.density
            textPaint.textSize = 15f * resources.displayMetrics.scaledDensity
            pillStroke.strokeWidth = 2f * dp

            particles.clear()
            val origins = listOf(
                w * 0.22f to h * 0.14f,
                w * 0.50f to h * 0.10f,
                w * 0.78f to h * 0.16f
            )
            val rng = Random(System.currentTimeMillis())
            origins.forEach { (ox, oy) ->
                repeat(34) { idx ->
                    val angle = rng.nextFloat() * (2f * Math.PI.toFloat())
                    val speed = (3.5f + rng.nextFloat() * 9.5f) * dp
                    particles.add(
                        Particle(
                            x = ox,
                            y = oy,
                            vx = cos(angle) * speed,
                            vy = sin(angle) * speed - 2.2f * dp,
                            size = (if (idx % 3 == 0) 4.5f else 7f) * dp,
                            color = palette[rng.nextInt(palette.size)],
                            isSpark = idx % 3 == 0,
                            rot = rng.nextFloat() * 360f,
                            vRot = (rng.nextFloat() - 0.5f) * 18f
                        )
                    )
                }
            }

            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1500L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    progress = anim.animatedValue as Float
                    val g = 0.28f * dp
                    particles.forEach { p ->
                        p.x += p.vx
                        p.y += p.vy
                        p.vy += g
                        p.vx *= 0.985f
                        p.rot += p.vRot
                    }
                    invalidate()
                    if (progress >= 0.99f) {
                        visibility = GONE
                    }
                }
                start()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visibility != VISIBLE) return
        val alphaFactor = when {
            progress < 0.7f -> 1f
            else -> ((1f - progress) / 0.3f).coerceIn(0f, 1f)
        }
        val maxAlpha = if (ambientLoop) 195f else 255f
        val a = (alphaFactor * maxAlpha).toInt().coerceIn(0, 255)

        particles.forEach { p ->
            paint.color = p.color
            paint.alpha = a
            if (p.isSpark) {
                canvas.drawCircle(p.x, p.y, p.size * 0.55f, paint)
            } else {
                canvas.save()
                canvas.translate(p.x, p.y)
                canvas.rotate(p.rot)
                canvas.drawRoundRect(
                    -p.size * 0.6f, -p.size * 0.3f,
                    p.size * 0.6f, p.size * 0.3f,
                    p.size * 0.2f, p.size * 0.2f, paint
                )
                canvas.restore()
            }
        }

        if (bannerText.isNotBlank()) {
            val dp = resources.displayMetrics.density
            val textW = textPaint.measureText(bannerText)
            val cx = width / 2f
            val cy = height * 0.14f
            val padH = 18f * dp
            val padV = 12f * dp
            val rect = RectF(cx - textW / 2f - padH, cy - padV - textPaint.textSize * 0.5f, cx + textW / 2f + padH, cy + padV)
            pillPaint.alpha = (alphaFactor * 235).toInt()
            pillStroke.alpha = a
            textPaint.alpha = a
            canvas.drawRoundRect(rect, 22f * dp, 22f * dp, pillPaint)
            canvas.drawRoundRect(rect, 22f * dp, 22f * dp, pillStroke)
            canvas.drawText(bannerText, cx, cy + textPaint.textSize * 0.18f, textPaint)
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}
