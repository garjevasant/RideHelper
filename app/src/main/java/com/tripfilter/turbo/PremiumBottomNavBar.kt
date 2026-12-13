package com.vasant.cab

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Premium 4-tab floating Royal Navy capsule bottom navigation:
 * - Glossy Royal Navy capsule with cyan top rim & animated golden bottom light border
 * - Smooth C1-continuous curved golden recessed U-pocket sliding under the active tab
 * - Active icon yellow neon glow + spring bounce; inactive icons crisp white
 */
class PremiumBottomNavBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    data class NavTabSpec(
        val id: Int,
        val iconRes: Int,
        val title: CharSequence
    )

    private data class TabItem(
        val id: Int,
        val iconRes: Int,
        val title: CharSequence,
        val container: LinearLayout,
        val icon: ImageView,
        val label: TextView
    )

    private val colorWhite = Color.parseColor("#FFFFFF")
    private val colorGold = Color.parseColor("#FFD21C")

    private val tabs = mutableListOf<TabItem>()
    private val pocketCanvas: NavPocketCanvasView
    private val row: LinearLayout

    private var onItemSelected: ((Int) -> Boolean)? = null
    private var currentId: Int = R.id.nav_home

    var selectedItemId: Int
        get() = currentId
        set(value) {
            selectTab(value, notify = false, animate = true)
        }

    init {
        clipChildren = false
        clipToPadding = false
        val dp = resources.displayMetrics.density

        val capsule = FrameLayout(context).apply {
            elevation = 12f * dp
            clipChildren = false
            clipToPadding = false
        }
        val capsuleLp = LayoutParams(LayoutParams.MATCH_PARENT, (64 * dp).toInt()).apply {
            gravity = Gravity.BOTTOM
            marginStart = (10 * dp).toInt()
            marginEnd = (10 * dp).toInt()
            bottomMargin = (8 * dp).toInt()
        }
        addView(capsule, capsuleLp)

        pocketCanvas = NavPocketCanvasView(context)
        capsule.addView(pocketCanvas, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        capsule.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        setTabs(
            listOf(
                NavTabSpec(R.id.nav_home, R.drawable.ic_home, context.getString(R.string.nav_home)),
                NavTabSpec(R.id.nav_rides, R.drawable.ic_rides, context.getString(R.string.nav_rides)),
                NavTabSpec(R.id.nav_revenue, R.drawable.ic_nav_revenue_chart, context.getString(R.string.nav_revenue)),
                NavTabSpec(R.id.nav_settings, R.drawable.ic_settings, context.getString(R.string.nav_settings)),
                NavTabSpec(R.id.nav_help, R.drawable.ic_help_tab, context.getString(R.string.nav_help))
            ),
            R.id.nav_home
        )
    }

    fun setTabs(items: List<NavTabSpec>, initialSelectedId: Int = items.firstOrNull()?.id ?: 0) {
        val dp = resources.displayMetrics.density
        tabs.clear()
        row.removeAllViews()
        val labelSizeSp = if (items.size >= 5) 10f else 11f
        items.forEach { spec ->
            row.addView(createTab(spec.id, spec.iconRes, spec.title, dp, labelSizeSp))
        }
        currentId = initialSelectedId
        post { selectTab(currentId, notify = false, animate = false) }
    }

    private fun createTab(
        id: Int,
        iconRes: Int,
        title: CharSequence,
        dp: Float,
        labelSizeSp: Float = 11f
    ): LinearLayout {
        val container = LinearLayout(context).apply {
            this.id = id
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding((2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt(), (7 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
        }
        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(colorWhite)
        }
        container.addView(icon, LinearLayout.LayoutParams((22 * dp).toInt(), (22 * dp).toInt()))

        val label = TextView(context).apply {
            text = title
            setTextColor(colorWhite)
            textSize = labelSizeSp
            maxLines = 1
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val labelLp = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = (2 * dp).toInt()
        }
        container.addView(label, labelLp)

        val item = TabItem(id, iconRes, title, container, icon, label)
        tabs.add(item)
        container.setOnClickListener {
            selectTab(id, notify = true, animate = true)
        }
        return container
    }

    fun setOnItemSelectedListener(listener: (Int) -> Boolean) {
        onItemSelected = listener
    }

    private fun selectTab(targetId: Int, notify: Boolean, animate: Boolean) {
        val target = tabs.firstOrNull { it.id == targetId } ?: return
        if (notify) {
            val accepted = onItemSelected?.invoke(targetId) ?: true
            if (!accepted) return
        }
        val prevId = currentId
        currentId = targetId
        val motionOk = animate && ValueAnimator.areAnimatorsEnabled()

        tabs.forEach { tab ->
            val active = tab.id == targetId
            val targetColor = if (active) colorGold else colorWhite
            if (motionOk) {
                val startColor = tab.label.currentTextColor
                if (startColor != targetColor) {
                    ValueAnimator.ofObject(ArgbEvaluator(), startColor, targetColor).apply {
                        duration = 300L
                        addUpdateListener { anim ->
                            val c = anim.animatedValue as Int
                            tab.icon.imageTintList = ColorStateList.valueOf(c)
                            tab.label.setTextColor(c)
                        }
                        start()
                    }
                }
                tab.icon.animate().cancel()
                if (active) {
                    tab.icon.animate()
                        .scaleX(1.16f)
                        .scaleY(1.16f)
                        .translationY(-2f * resources.displayMetrics.density)
                        .setDuration(250L)
                        .setInterpolator(OvershootInterpolator(2.2f))
                        .start()
                } else {
                    tab.icon.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationY(0f)
                        .setDuration(220L)
                        .start()
                }
            } else {
                tab.icon.imageTintList = ColorStateList.valueOf(targetColor)
                tab.label.setTextColor(targetColor)
                val s = if (active) 1.12f else 1f
                tab.icon.scaleX = s
                tab.icon.scaleY = s
            }
        }

        target.container.post {
            val cx = target.container.left + target.container.width / 2f
            val w = target.container.width.toFloat()
            pocketCanvas.moveTo(cx, w, motionOk && prevId != targetId)
        }
    }

    private class NavPocketCanvasView(context: Context) : View(context) {
        private var currentX = -1f
        private var startX = -1f
        private var targetX = -1f
        private var tabWidth = 0f
        private var shimmerPhase = 0f

        private var slideAnimator: ValueAnimator? = null
        private var shimmerAnimator: ValueAnimator? = null

        private val capsulePath = Path()
        private val pocketPath = Path()

        private val navyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val topCyanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val bottomGoldGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val pocketFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val pocketStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val iconAuraPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (ValueAnimator.areAnimatorsEnabled() && shimmerAnimator == null) {
                shimmerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 3200L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        shimmerPhase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        }

        override fun onDetachedFromWindow() {
            slideAnimator?.cancel()
            shimmerAnimator?.cancel()
            shimmerAnimator = null
            super.onDetachedFromWindow()
        }

        fun moveTo(cx: Float, width: Float, animate: Boolean) {
            tabWidth = width
            if (currentX < 0f || !animate) {
                slideAnimator?.cancel()
                currentX = cx
                startX = cx
                targetX = cx
                invalidate()
                return
            }
            startX = currentX
            targetX = cx
            slideAnimator?.cancel()
            slideAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 400L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    currentX = startX + (targetX - startX) * t
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val dp = resources.displayMetrics.density

            val pad = 4f * dp
            val topY = pad
            val botY = h - pad
            val r = (botY - topY) / 2f
            val capsuleRect = RectF(pad, topY, w - pad, botY)

            // 1. Glossy Royal Navy Capsule
            capsulePath.reset()
            capsulePath.addRoundRect(capsuleRect, r, r, Path.Direction.CW)
            navyFillPaint.shader = LinearGradient(
                0f, topY, 0f, botY,
                intArrayOf(
                    Color.parseColor("#0B3E8C"),
                    Color.parseColor("#082D69"),
                    Color.parseColor("#041434")
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(capsulePath, navyFillPaint)

            // 2. Cyan-Blue Glossy Top Rim
            topCyanPaint.strokeWidth = 1.8f * dp
            topCyanPaint.shader = LinearGradient(
                0f, topY, 0f, botY * 0.65f,
                intArrayOf(Color.parseColor("#CC35B8FF"), Color.parseColor("#220759C9"), Color.TRANSPARENT),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(capsulePath, topCyanPaint)

            // 3. Active Tab Golden Icon Neon Glow (no downward pocket)
            if (currentX >= 0f && tabWidth > 0f) {
                val auraR = 26f * dp
                val auraY = topY + (botY - topY) * 0.44f
                iconAuraPaint.shader = RadialGradient(
                    currentX, auraY, auraR,
                    intArrayOf(
                        Color.parseColor("#88FFD21C"),
                        Color.parseColor("#2EFF8A00"),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(currentX, auraY, auraR, iconAuraPaint)
            }

            // 4. Bottom Animated Golden Light Border
            val shimmerX = w * shimmerPhase
            bottomGoldGlowPaint.strokeCap = Paint.Cap.ROUND
            bottomGoldGlowPaint.shader = LinearGradient(
                shimmerX - w * 0.35f, 0f, shimmerX + w * 0.35f, 0f,
                intArrayOf(
                    Color.parseColor("#CCFF8A00"),
                    Color.parseColor("#FFFFD21C"),
                    Color.parseColor("#FFFFF6B3"),
                    Color.parseColor("#FFFFD21C"),
                    Color.parseColor("#CCFF8A00")
                ),
                floatArrayOf(0f, 0.30f, 0.5f, 0.70f, 1f),
                Shader.TileMode.CLAMP
            )
            val lineStart = pad + r * 0.70f
            val lineEnd = w - pad - r * 0.70f
            bottomGoldGlowPaint.strokeWidth = 6f * dp
            bottomGoldGlowPaint.alpha = 80
            canvas.drawLine(lineStart, botY, lineEnd, botY, bottomGoldGlowPaint)

            bottomGoldGlowPaint.strokeWidth = 2.0f * dp
            bottomGoldGlowPaint.alpha = 255
            canvas.drawLine(lineStart, botY, lineEnd, botY, bottomGoldGlowPaint)
        }
    }
}
