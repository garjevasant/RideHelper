package com.vasant.cab

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.max
import kotlin.math.min

object AdminPalette {
    const val BAR = 0xFF4F7CFF.toInt()
    const val BAR_SELECTED = 0xFFB7F36B.toInt()
    const val TEXT = 0xFFF2F5FF.toInt()
    const val TEXT_DIM = 0xFF9AA6D1.toInt()
    const val TRACK = 0xFF232C52.toInt()
    const val GRID = 0x24FFFFFF

    fun forApp(app: String): Int = when (app.lowercase()) {
        "ola" -> 0xFFB7F36B.toInt()
        "uber" -> 0xFFE8ECFF.toInt()
        "rapido" -> 0xFFFFD24C.toInt()
        "bharattaxi" -> 0xFF5CC8FF.toInt()
        else -> 0xFFB592FF.toInt()
    }
}

// ─────────────────────────────────────────────────────────────
//  Bar chart: last-N-days revenue. Tap a bar to select it.
// ─────────────────────────────────────────────────────────────
class AdminBarChartView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Bar(val label: String, val value: Double, val highlight: Boolean = false)

    var onBarSelected: ((Int, Bar) -> Unit)? = null

    private var bars: List<Bar> = emptyList()
    private var selected = -1
    private var progress = 1f
    private var animator: ValueAnimator? = null

    private val d = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val rect = RectF()

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1A60A5FA
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x2994A3B8
        strokeWidth = d
        pathEffect = DashPathEffect(floatArrayOf(6f * d, 5f * d), 0f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AdminPalette.TEXT_DIM; textSize = 11 * sp; textAlign = Paint.Align.CENTER
    }
    private val activeLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD21C"); textSize = 11 * sp; textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AdminPalette.TEXT; textSize = 10.5f * sp; textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val dimValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3CBD5E1.toInt(); textSize = 9.5f * sp; textAlign = Paint.Align.CENTER
    }

    fun setBars(newBars: List<Bar>) {
        bars = newBars
        selected = bars.indexOfLast { it.highlight }
        contentDescription = bars.joinToString(". ") { "${it.label}: ${AdminFormat.money(it.value)}" }
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700
            interpolator = OvershootInterpolator(0.85f)
            addUpdateListener { progress = (it.animatedValue as Float).coerceAtLeast(0f); invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun slotWidth(): Float = (width - paddingLeft - paddingRight - 8 * d) / max(bars.size, 1)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (bars.isEmpty()) return
        val left = paddingLeft + 4 * d
        val right = width - paddingRight - 4 * d
        val top = paddingTop + 24 * d
        val bottom = height - paddingBottom - 26 * d
        val chartH = bottom - top
        val maxValue = bars.maxOf { it.value }.coerceAtLeast(1.0)

        for (i in 0..2) {
            val y = bottom - chartH * i / 2f
            canvas.drawLine(left, y, right, y, gridPaint)
        }

        val slot = slotWidth()
        val barW = slot * 0.48f
        bars.forEachIndexed { i, bar ->
            val cx = left + slot * i + slot / 2f
            val isSel = i == selected
            // Subtle background track capsule
            rect.set(cx - barW / 2f, top, cx + barW / 2f, bottom)
            canvas.drawRoundRect(rect, 9 * d, 9 * d, trackPaint)

            val h = ((bar.value / maxValue).toFloat() * chartH * progress).coerceIn(0f, chartH)
            val barTop = bottom - max(h, 4 * d)
            rect.set(cx - barW / 2f, barTop, cx + barW / 2f, bottom)

            if (isSel) {
                glowPaint.color = 0x385CF29B
                val halo = RectF(rect.left - 3 * d, rect.top - 3 * d, rect.right + 3 * d, rect.bottom)
                canvas.drawRoundRect(halo, 11 * d, 11 * d, glowPaint)
                barPaint.shader = LinearGradient(
                    cx, barTop, cx, bottom,
                    intArrayOf(Color.parseColor("#FFD21C"), Color.parseColor("#5CF29B"), Color.parseColor("#0EA5E9")),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                barPaint.shader = LinearGradient(
                    cx, barTop, cx, bottom,
                    intArrayOf(Color.parseColor("#38BDF8"), Color.parseColor("#3B82F6"), Color.parseColor("#1E40AF")),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRoundRect(rect, 9 * d, 9 * d, barPaint)
            barPaint.shader = null

            if (bar.value > 0.0) {
                val p = if (isSel) valuePaint else dimValuePaint
                if (isSel) valuePaint.color = Color.parseColor("#FFD21C")
                canvas.drawText(AdminFormat.short(bar.value), cx, barTop - 6 * d, p)
            }
            canvas.drawText(bar.label, cx, height - paddingBottom - 6 * d, if (isSel) activeLabelPaint else labelPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bars.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                val index = ((event.x - paddingLeft - 4 * d) / slotWidth()).toInt().coerceIn(0, bars.lastIndex)
                selected = index
                invalidate()
                performClick()
                onBarSelected?.invoke(index, bars[index])
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

// ─────────────────────────────────────────────────────────────
//  Donut chart: share of rides per app
// ─────────────────────────────────────────────────────────────
class AdminDonutChartView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Slice(val label: String, val value: Double, val color: Int)

    var centerTitle: String = ""
    var centerSubtitle: String = ""

    private var slices: List<Slice> = emptyList()
    private var progress = 1f
    private var animator: ValueAnimator? = null

    private val d = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val oval = RectF()

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 20 * d; strokeCap = Paint.Cap.BUTT
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 20 * d; color = AdminPalette.TRACK
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AdminPalette.TEXT; textSize = 24 * sp; textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AdminPalette.TEXT_DIM; textSize = 12 * sp; textAlign = Paint.Align.CENTER
    }

    fun setSlices(newSlices: List<Slice>) {
        slices = newSlices.filter { it.value > 0.0 }
        contentDescription = slices.joinToString(". ") { "${it.label}: ${it.value.toInt()}" }
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700
            interpolator = DecelerateInterpolator()
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom).toFloat()
        val stroke = arcPaint.strokeWidth
        val cx = width / 2f
        val cy = height / 2f
        oval.set(cx - size / 2f + stroke / 2f, cy - size / 2f + stroke / 2f,
            cx + size / 2f - stroke / 2f, cy + size / 2f - stroke / 2f)
        canvas.drawArc(oval, 0f, 360f, false, trackPaint)

        val total = slices.sumOf { it.value }
        if (total > 0.0) {
            var start = -90f
            slices.forEach { slice ->
                val sweep = (slice.value / total * 360.0).toFloat()
                val gap = if (slices.size > 1) 3f else 0f
                arcPaint.color = slice.color
                canvas.drawArc(oval, start + gap / 2f, max(sweep - gap, 0.5f) * progress, false, arcPaint)
                start += sweep
            }
        }
        canvas.drawText(centerTitle, cx, cy + 6 * d, titlePaint)
        canvas.drawText(centerSubtitle, cx, cy + 26 * d, subtitlePaint)
    }
}
