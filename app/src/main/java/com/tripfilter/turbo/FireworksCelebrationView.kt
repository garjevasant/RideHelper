package com.vasant.cab

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Advanced fireworks + confetti celebration overlay.
 *
 * - Rockets launch from the bottom with a spark trail, then explode at the apex
 * - 9 shell types: Peony, Chrysanthemum, Willow, Palm, Ring, Heart, Star, Crackle, Glitter
 * - Streak trails, glow, ember colour fade, twinkle, secondary crackle pops
 * - Explosion flash + shockwave ring
 * - Party-popper confetti cannons + confetti rain with flip/flutter
 * - Banner pops in with overshoot, pulses, fades out
 * - Frame-time based physics (same speed on 60/90/120 Hz), pooled objects (zero allocation per frame)
 *
 * Public API is unchanged: startAmbientLoop(), stopAmbientLoop(), startCelebration(message).
 */
class FireworksCelebrationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Shell { PEONY, CHRYSANTHEMUM, WILLOW, PALM, RING, HEART, STAR, CRACKLE, GLITTER }

    private enum class Mode { IDLE, AMBIENT, CELEBRATION }

    private class Particle {
        var alive = false
        var x = 0f; var y = 0f
        var vx = 0f; var vy = 0f
        var age = 0f; var maxLife = 1f
        var size = 1f
        var color = 0; var endColor = 0
        var drag = 0f; var grav = 0f
        var trail = 0f
        var kind = 0
        var twinkle = 0f; var phase = 0f
        var rot = 0f; var vRot = 0f
        var freq = 0f; var sway = 0f
    }

    private class Rocket {
        var alive = false
        var x0 = 0f; var y0 = 0f; var x1 = 0f; var y1 = 0f
        var x = 0f; var y = 0f; var px = 0f; var py = 0f
        var t = 0f; var dur = 1f
        var color = 0
        var shell = Shell.PEONY
        var trailAcc = 0f
    }

    private class Flash {
        var alive = false
        var x = 0f; var y = 0f
        var age = 0f; var dur = 0.5f
        var color = 0
    }

    private class Cue(val t: Float, val type: Int, val x: Float, val shell: Shell)

    // ---------------------------------------------------------------- public options

    /** Turn on for dark backgrounds: sparks blend additively (SCREEN) for a brighter glow. */
    var additiveGlow: Boolean = false
        set(value) {
            field = value
            val m = if (value) PorterDuffXfermode(PorterDuff.Mode.SCREEN) else null
            sparkPaint.xfermode = m
            glowPaint.xfermode = m
            corePaint.xfermode = m
            invalidate()
        }

    /** Light haptic tick when celebration starts. */
    var haptics: Boolean = true

    /** Called once when a celebration has fully finished (view is GONE by then). */
    var onCelebrationEnd: (() -> Unit)? = null

    /** Vertical position of the banner (fraction of view height). */
    var bannerTopFraction: Float = 0.12f

    // ---------------------------------------------------------------- state

    private val dp: Float = resources.displayMetrics.density
    private val baseTextSize = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, 16f, resources.displayMetrics
    )

    private val rng = Random(System.nanoTime())

    private val particles = Array(MAX_PARTICLES) { Particle() }
    private val rockets = Array(MAX_ROCKETS) { Rocket() }
    private val flashes = Array(MAX_FLASHES) { Flash() }
    private val cues = ArrayList<Cue>()
    private var cueIdx = 0
    private var cursor = 0

    private var mode = Mode.IDLE
    private var running = false
    private var lastNanos = 0L
    private var clock = 0f
    private var power = 1f
    private var nextLaunch = 0f
    private var confettiAcc = 0f
    private var celebDuration = 3f
    private var bannerText = ""

    private val ambientShells = arrayOf(
        Shell.PEONY, Shell.PEONY, Shell.CHRYSANTHEMUM, Shell.WILLOW,
        Shell.RING, Shell.CRACKLE, Shell.GLITTER, Shell.PALM
    )

    // ---------------------------------------------------------------- paints

    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val confettiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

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
        strokeWidth = 2f * dp
    }
    private val pillGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FBBF24")
    }
    private val bannerRect = RectF()

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    // ---------------------------------------------------------------- public API

    fun startAmbientLoop() {
        if (mode == Mode.AMBIENT) {
            visibility = VISIBLE
            startLoop()
            return
        }
        resetState()
        mode = Mode.AMBIENT
        power = 0.8f
        bannerText = ""
        nextLaunch = 0.05f
        visibility = VISIBLE
        startLoop()
    }

    fun stopAmbientLoop() {
        stopLoop()
        resetState()
        mode = Mode.IDLE
        visibility = GONE
    }

    /**
     * Full celebration: popper confetti, a scripted fireworks show, finale barrage and a banner.
     * [durationMs] is the length of the scripted show; remaining sparks fade out naturally after it.
     */
    @JvmOverloads
    fun startCelebration(message: String, durationMs: Long = 3000L) {
        resetState()
        mode = Mode.CELEBRATION
        power = 1f
        bannerText = message
        celebDuration = (durationMs.coerceAtLeast(1200L)) / 1000f
        buildCues(celebDuration)
        visibility = VISIBLE
        if (haptics) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        startLoop()
    }

    // ---------------------------------------------------------------- loop

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val now = System.nanoTime()
            val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.033f)
            lastNanos = now
            step(dt)
            invalidate()
            if (running) postOnAnimation(this)
        }
    }

    private fun startLoop() {
        if (running) return
        running = true
        lastNanos = System.nanoTime()
        postOnAnimation(ticker)
    }

    private fun stopLoop() {
        running = false
        removeCallbacks(ticker)
    }

    private fun resetState() {
        for (p in particles) p.alive = false
        for (r in rockets) r.alive = false
        for (f in flashes) f.alive = false
        cues.clear()
        cueIdx = 0
        clock = 0f
        confettiAcc = 0f
        nextLaunch = 0f
    }

    private fun finishCelebration() {
        stopLoop()
        resetState()
        mode = Mode.IDLE
        bannerText = ""
        visibility = GONE
        onCelebrationEnd?.invoke()
    }

    private fun step(dt: Float) {
        clock += dt
        when (mode) {
            Mode.IDLE -> return
            Mode.AMBIENT -> {
                nextLaunch -= dt
                if (nextLaunch <= 0f) {
                    launch(rr(0.12f, 0.88f), ambientShells[rng.nextInt(ambientShells.size)])
                    nextLaunch = rr(0.45f, 1.05f)
                }
            }
            Mode.CELEBRATION -> {
                while (cueIdx < cues.size && cues[cueIdx].t <= clock) {
                    fireCue(cues[cueIdx])
                    cueIdx++
                }
                if (clock > celebDuration * 0.25f && clock < celebDuration * 0.9f) {
                    confettiAcc += dt * 60f
                    while (confettiAcc >= 1f) {
                        confettiAcc -= 1f
                        rain()
                    }
                }
            }
        }

        updateRockets(dt)
        updateFlashes(dt)
        updateParticles(dt)

        if (mode == Mode.CELEBRATION && clock > celebDuration) {
            if (clock > celebDuration + 9f || (cueIdx >= cues.size && !anyActive())) {
                finishCelebration()
            }
        }
    }

    private fun anyActive(): Boolean {
        for (r in rockets) if (r.alive) return true
        for (f in flashes) if (f.alive) return true
        for (p in particles) if (p.alive) return true
        return false
    }

    // ---------------------------------------------------------------- celebration script

    private fun buildCues(d: Float) {
        cues.clear()
        cueIdx = 0
        val k = d / 3f
        fun add(t: Float, type: Int, x: Float, shell: Shell = Shell.PEONY) {
            cues.add(Cue(t * k, type, x, shell))
        }
        add(0.00f, CUE_POPPER_L, 0f)
        add(0.00f, CUE_POPPER_R, 1f)
        add(0.05f, CUE_ROCKET, 0.50f, Shell.PEONY)
        add(0.30f, CUE_ROCKET, 0.22f, Shell.RING)
        add(0.55f, CUE_ROCKET, 0.78f, Shell.CHRYSANTHEMUM)
        add(0.85f, CUE_ROCKET, 0.35f, Shell.STAR)
        add(1.10f, CUE_ROCKET, 0.65f, Shell.HEART)
        add(1.40f, CUE_ROCKET, 0.50f, Shell.WILLOW)
        add(1.70f, CUE_ROCKET, 0.20f, Shell.CRACKLE)
        add(1.80f, CUE_ROCKET, 0.80f, Shell.GLITTER)
        add(2.20f, CUE_POPPER_L, 0f)
        add(2.20f, CUE_POPPER_R, 1f)
        val finale = arrayOf(
            Shell.PEONY, Shell.PALM, Shell.CHRYSANTHEMUM, Shell.RING,
            Shell.PEONY, Shell.CRACKLE, Shell.HEART
        )
        finale.forEachIndexed { i, s ->
            add(2.00f + i * 0.10f, CUE_ROCKET, 0.12f + 0.76f * ((i * 0.381966f) % 1f), s)
        }
        cues.sortBy { it.t }
    }

    private fun fireCue(c: Cue) {
        when (c.type) {
            CUE_ROCKET -> launch(c.x, c.shell)
            CUE_POPPER_L -> popper(true)
            CUE_POPPER_R -> popper(false)
        }
    }

    // ---------------------------------------------------------------- geometry helpers

    private val vw: Float get() = if (width > 0) width.toFloat() else resources.displayMetrics.widthPixels.toFloat()
    private val vh: Float get() = if (height > 0) height.toFloat() else resources.displayMetrics.heightPixels.toFloat()
    private val shellScale: Float get() = (vw / dp / 360f).coerceIn(0.8f, 1.5f)

    private fun rr(a: Float, b: Float): Float = a + rng.nextFloat() * (b - a)

    private fun pickColor(avoid: Int = 0): Int {
        var c = shellColors[rng.nextInt(shellColors.size)]
        if (c == avoid) c = shellColors[(shellColors.indexOf(c) + 3) % shellColors.size]
        return c
    }

    private fun lerpColor(a: Int, b: Int, t: Float): Int {
        val r = (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt()
        val g = (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt()
        val bl = (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt()
        return Color.rgb(r, g, bl)
    }

    private fun easeOutBack(t: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val u = t - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    // ---------------------------------------------------------------- spawning

    private fun spawn(
        x: Float, y: Float, vx: Float, vy: Float,
        life: Float, size: Float, color: Int,
        drag: Float, grav: Float, trail: Float = 0f,
        kind: Int = KIND_SPARK, endColor: Int = 0, twinkle: Float = 0f
    ): Particle? {
        for (i in 0 until MAX_PARTICLES) {
            val idx = (cursor + i) % MAX_PARTICLES
            val p = particles[idx]
            if (!p.alive) {
                cursor = (idx + 1) % MAX_PARTICLES
                p.alive = true
                p.x = x; p.y = y; p.vx = vx; p.vy = vy
                p.age = 0f; p.maxLife = life
                p.size = size; p.color = color; p.endColor = endColor
                p.drag = drag; p.grav = grav; p.trail = trail
                p.kind = kind; p.twinkle = twinkle
                p.phase = rng.nextFloat() * TWO_PI
                p.rot = 0f; p.vRot = 0f; p.freq = 0f; p.sway = 0f
                return p
            }
        }
        return null
    }

    private fun launch(xFrac: Float, shell: Shell, color: Int = pickColor()) {
        val r = rockets.firstOrNull { !it.alive } ?: return
        val w = vw
        val h = vh
        r.alive = true
        r.x0 = (w * (xFrac + rr(-0.04f, 0.04f))).coerceIn(w * 0.06f, w * 0.94f)
        r.y0 = h + 12f * dp
        r.x1 = (r.x0 + rr(-0.06f, 0.06f) * w).coerceIn(w * 0.10f, w * 0.90f)
        r.y1 = h * rr(0.26f, 0.46f)
        r.x = r.x0; r.y = r.y0; r.px = r.x0; r.py = r.y0
        r.t = 0f
        r.dur = rr(0.62f, 0.95f)
        r.color = color
        r.shell = shell
        r.trailAcc = 0f
    }

    private fun addFlash(x: Float, y: Float, color: Int) {
        val f = flashes.firstOrNull { !it.alive } ?: return
        f.alive = true
        f.x = x; f.y = y; f.color = color
        f.age = 0f; f.dur = 0.5f
    }

    // ---------------------------------------------------------------- confetti

    private fun confetti(x: Float, y: Float, vx: Float, vy: Float, life: Float) {
        val p = spawn(
            x, y, vx, vy, life, rr(5f, 8.5f) * dp,
            confettiColors[rng.nextInt(confettiColors.size)],
            2.4f, 300f * dp, 0f, KIND_CONFETTI
        ) ?: return
        p.rot = rr(0f, 360f)
        p.vRot = rr(-540f, 540f)
        p.freq = rr(4f, 9f)
        p.sway = rr(12f, 34f) * dp
    }

    private fun popper(left: Boolean) {
        val w = vw
        val h = vh
        val ox = if (left) w * 0.03f else w * 0.97f
        val oy = h * 0.97f
        val dir = if (left) -65f else -115f
        for (i in 0 until 44) {
            val ang = Math.toRadians((dir + rr(-24f, 24f)).toDouble()).toFloat()
            val sp = rr(550f, 1100f) * dp
            confetti(ox, oy, cos(ang) * sp, sin(ang) * sp, rr(2.6f, 3.6f))
        }
    }

    private fun rain() {
        confetti(rr(0f, vw), -10f * dp, rr(-20f, 20f) * dp, rr(40f, 120f) * dp, rr(2.8f, 3.6f))
    }

    // ---------------------------------------------------------------- explosions

    private fun explode(x: Float, y: Float, shell: Shell, base: Int) {
        val s = shellScale * dp * power
        val c2 = pickColor(base)
        addFlash(x, y, base)
        when (shell) {
            Shell.PEONY -> {
                sphere(x, y, 64, 240f * s, base, c2, if (rng.nextBoolean()) 0.5f else 0f,
                    1.7f, 1.9f, 40f * dp, 0.05f, 2.6f * dp)
                sphere(x, y, 20, 110f * s, Color.WHITE, Color.WHITE, 0f,
                    1.0f, 2.2f, 30f * dp, 0.03f, 2.0f * dp)
            }
            Shell.CHRYSANTHEMUM -> {
                sphere(x, y, 84, 250f * s, base, c2, 0.25f,
                    2.1f, 1.7f, 45f * dp, 0.11f, 2.2f * dp, end = EMBER)
            }
            Shell.WILLOW -> {
                val wc = if (rng.nextBoolean()) WILLOW_GOLD else SILVER
                sphere(x, y, 58, 200f * s, wc, wc, 0f,
                    2.8f, 1.25f, 85f * dp, 0.09f, 2.3f * dp, end = EMBER)
                sphere(x, y, 24, 120f * s, Color.WHITE, wc, 0.5f,
                    1.8f, 1.5f, 60f * dp, 0f, 1.8f * dp, twinkle = 12f)
            }
            Shell.PALM -> {
                val arms = 7
                val off = rr(0f, TWO_PI)
                for (i in 0 until arms) {
                    val a = off + i * TWO_PI / arms
                    for (j in 0 until 9) {
                        val sp = (120f + j * 18f) * s
                        val aj = a + rr(-0.05f, 0.05f)
                        spawn(x, y, cos(aj) * sp, sin(aj) * sp, 2.0f + j * 0.03f, 3.2f * dp,
                            if (i % 2 == 0) base else c2, 1.5f, 95f * dp, 0.12f, KIND_SPARK, EMBER)
                    }
                }
                sphere(x, y, 16, 60f * s, Color.WHITE, Color.WHITE, 0f,
                    0.9f, 2.4f, 20f * dp, 0f, 2f * dp, twinkle = 10f)
            }
            Shell.RING -> {
                val squash = rr(0.3f, 1f)
                val rot = rr(0f, TWO_PI)
                ring(x, y, 46, 225f * s, squash, rot, base, 1.5f, 2.8f * dp)
                ring(x, y, 26, 120f * s, squash, rot, c2, 1.3f, 2.4f * dp)
            }
            Shell.HEART -> {
                val hc = if (rng.nextBoolean()) PINK else ROSE
                val rot = rr(-0.3f, 0.3f)
                val cr = cos(rot)
                val sr = sin(rot)
                val k = 235f * s / 17f
                val n = 60
                for (i in 0 until n) {
                    val t = i * TWO_PI / n
                    val st = sin(t)
                    val hx = 16f * st * st * st
                    val hy = -(13f * cos(t) - 5f * cos(2f * t) - 2f * cos(3f * t) - cos(4f * t))
                    val ux = hx * k
                    val uy = hy * k
                    spawn(x, y, ux * cr - uy * sr, ux * sr + uy * cr, rr(1.7f, 1.9f), 3f * dp,
                        hc, 2.0f, 18f * dp, 0.04f)
                }
                sphere(x, y, 18, 70f * s, Color.WHITE, hc, 0.4f,
                    1.0f, 2.2f, 20f * dp, 0f, 2f * dp, twinkle = 10f)
            }
            Shell.STAR -> {
                val rot = rr(0f, TWO_PI)
                val sp = 235f * s
                val m = 6
                for (k in 0 until 10) {
                    val a0 = rot + k * PI.toFloat() / 5f - PI.toFloat() / 2f
                    val r0 = if (k % 2 == 0) 1f else 0.42f
                    val a1 = rot + (k + 1) * PI.toFloat() / 5f - PI.toFloat() / 2f
                    val r1 = if ((k + 1) % 2 == 0) 1f else 0.42f
                    val x0 = cos(a0) * r0
                    val y0 = sin(a0) * r0
                    val x1 = cos(a1) * r1
                    val y1 = sin(a1) * r1
                    for (j in 0 until m) {
                        val f = j / m.toFloat()
                        val px = x0 + (x1 - x0) * f
                        val py = y0 + (y1 - y0) * f
                        spawn(x, y, px * sp, py * sp, rr(1.55f, 1.7f), 3f * dp,
                            if (k % 2 == 0) base else c2, 2.0f, 20f * dp, 0.05f)
                    }
                }
                sphere(x, y, 16, 60f * s, Color.WHITE, Color.WHITE, 0f,
                    1.0f, 2.2f, 20f * dp, 0f, 2f * dp, twinkle = 10f)
            }
            Shell.CRACKLE -> {
                sphere(x, y, 54, 230f * s, base, c2, 0.3f,
                    1.5f, 1.9f, 45f * dp, 0.05f, 2.8f * dp, kind = KIND_CRACKLE)
            }
            Shell.GLITTER -> {
                sphere(x, y, 72, 210f * s, base, Color.WHITE, 0.55f,
                    2.0f, 1.6f, 35f * dp, 0f, 2.3f * dp, twinkle = 14f)
            }
        }
    }

    /** Evenly distributed (Fibonacci) sphere projected to 2D with a random tilt. */
    private fun sphere(
        x: Float, y: Float, n: Int, speed: Float,
        c1: Int, c2: Int, mix: Float,
        life: Float, drag: Float, grav: Float, trail: Float, size: Float,
        end: Int = 0, kind: Int = KIND_SPARK, twinkle: Float = 0f
    ) {
        val tilt = rr(-0.9f, 0.9f)
        val ct = cos(tilt)
        val st = sin(tilt)
        for (i in 0 until n) {
            val z = 1f - 2f * (i + 0.5f) / n
            val r = sqrt(1f - z * z)
            val a = i * GOLDEN
            val px = cos(a) * r
            val py = sin(a) * r
            val py2 = py * ct - z * st
            val sp = speed * rr(0.94f, 1.06f)
            spawn(x, y, px * sp, py2 * sp, life * rr(0.85f, 1.15f), size,
                if (rng.nextFloat() < mix) c2 else c1,
                drag, grav, trail, kind, end, twinkle)
        }
    }

    private fun ring(
        x: Float, y: Float, n: Int, speed: Float, squash: Float, rot: Float,
        color: Int, life: Float, size: Float
    ) {
        val cr = cos(rot)
        val sr = sin(rot)
        for (i in 0 until n) {
            val a = i * TWO_PI / n
            val ux = cos(a) * speed
            val uy = sin(a) * speed * squash
            spawn(x, y, ux * cr - uy * sr, ux * sr + uy * cr, life * rr(0.95f, 1.05f), size,
                color, 2.0f, 22f * dp, 0.05f)
        }
    }

    private fun crackle(x: Float, y: Float) {
        for (i in 0 until 3) {
            val a = rr(0f, TWO_PI)
            val sp = rr(30f, 90f) * dp
            spawn(x, y, cos(a) * sp, sin(a) * sp, rr(0.16f, 0.34f), 1.6f * dp,
                if (rng.nextBoolean()) Color.WHITE else GOLD, 3f, 0f, 0f,
                KIND_SPARK, 0, 22f)
        }
    }

    // ---------------------------------------------------------------- updates

    private fun updateRockets(dt: Float) {
        for (r in rockets) {
            if (!r.alive) continue
            r.t += dt
            val p = min(r.t / r.dur, 1f)
            val e = 1f - (1f - p) * (1f - p)
            r.px = r.x
            r.py = r.y
            r.x = r.x0 + (r.x1 - r.x0) * p + sin(p * 22f) * 2.2f * dp * (1f - p)
            r.y = r.y0 + (r.y1 - r.y0) * e

            r.trailAcc += dt * 110f
            while (r.trailAcc >= 1f) {
                r.trailAcc -= 1f
                val f = rng.nextFloat()
                spawn(
                    r.px + (r.x - r.px) * f + rr(-1f, 1f) * dp,
                    r.py + (r.y - r.py) * f,
                    rr(-14f, 14f) * dp, rr(30f, 90f) * dp,
                    rr(0.3f, 0.6f), 1.7f * dp,
                    if (rng.nextInt(3) == 0) Color.WHITE else GOLD,
                    1.8f, 50f * dp, 0.02f, KIND_SPARK, EMBER
                )
            }
            if (p >= 1f) {
                r.alive = false
                explode(r.x, r.y, r.shell, r.color)
            }
        }
    }

    private fun updateFlashes(dt: Float) {
        for (f in flashes) {
            if (!f.alive) continue
            f.age += dt
            if (f.age >= f.dur) f.alive = false
        }
    }

    private fun updateParticles(dt: Float) {
        for (p in particles) {
            if (!p.alive) continue
            p.age += dt
            if (p.age >= p.maxLife) {
                p.alive = false
                if (p.kind == KIND_CRACKLE) crackle(p.x, p.y)
                continue
            }
            val f = 1f / (1f + p.drag * dt)
            p.vx *= f
            p.vy = p.vy * f + p.grav * dt
            if (p.kind == KIND_CONFETTI) {
                p.x += sin(p.phase + p.age * p.freq) * p.sway * dt
                p.rot += p.vRot * dt
            }
            p.x += p.vx * dt
            p.y += p.vy * dt
        }
    }

    // ---------------------------------------------------------------- drawing

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (mode == Mode.IDLE) return
        val ga = if (mode == Mode.AMBIENT) 0.8f else 1f

        drawFlashes(canvas, ga)

        for (p in particles) {
            if (!p.alive) continue
            val t = p.age / p.maxLife
            val env = if (t < 0.65f) 1f else ((1f - t) / 0.35f).coerceIn(0f, 1f)
            var alpha = env * ga
            if (p.twinkle > 0f) {
                alpha *= 0.45f + 0.55f * (0.5f + 0.5f * sin(p.phase + p.age * p.twinkle * TWO_PI))
            }
            val a = (alpha * 255f).toInt().coerceIn(0, 255)
            if (a <= 0) continue

            if (p.kind == KIND_CONFETTI) {
                val flip = abs(cos(p.phase + p.age * p.freq)) * 0.85f + 0.15f
                confettiPaint.color = p.color
                confettiPaint.alpha = a
                canvas.save()
                canvas.translate(p.x, p.y)
                canvas.rotate(p.rot)
                canvas.drawRoundRect(
                    -p.size * 0.6f, -p.size * 0.3f * flip,
                    p.size * 0.6f, p.size * 0.3f * flip,
                    p.size * 0.12f, p.size * 0.12f, confettiPaint
                )
                canvas.restore()
                continue
            }

            val col = if (p.endColor != 0) lerpColor(p.color, p.endColor, t * t) else p.color
            val sz = p.size * (1f - 0.45f * t)

            if (p.trail > 0f) {
                sparkPaint.color = col
                sparkPaint.alpha = a
                sparkPaint.strokeWidth = sz
                canvas.drawLine(
                    p.x - p.vx * p.trail, p.y - p.vy * p.trail,
                    p.x, p.y, sparkPaint
                )
            }
            glowPaint.color = col
            glowPaint.alpha = (a * 0.22f).toInt()
            canvas.drawCircle(p.x, p.y, sz * 2.4f, glowPaint)
            corePaint.alpha = (a * 0.9f).toInt()
            canvas.drawCircle(p.x, p.y, sz * 0.6f, corePaint)
        }

        drawRockets(canvas, ga)
        drawBanner(canvas)
    }

    private fun drawFlashes(canvas: Canvas, ga: Float) {
        for (f in flashes) {
            if (!f.alive) continue
            val t = f.age / f.dur
            val e = 1f - (1f - t) * (1f - t)
            val inv = 1f - t
            val r = (30f + 130f * e) * dp * shellScale * power

            flashPaint.color = f.color
            flashPaint.alpha = (inv * inv * 70f * ga).toInt()
            canvas.drawCircle(f.x, f.y, r * 0.7f, flashPaint)

            flashPaint.color = Color.WHITE
            flashPaint.alpha = (inv * inv * inv * 130f * ga).toInt()
            canvas.drawCircle(f.x, f.y, r * 0.28f, flashPaint)

            ringPaint.color = f.color
            ringPaint.alpha = (inv * 110f * ga).toInt()
            ringPaint.strokeWidth = 2f * dp * inv + 0.5f
            canvas.drawCircle(f.x, f.y, r * 1.15f, ringPaint)
        }
    }

    private fun drawRockets(canvas: Canvas, ga: Float) {
        for (r in rockets) {
            if (!r.alive) continue
            glowPaint.color = r.color
            glowPaint.alpha = (80f * ga).toInt()
            canvas.drawCircle(r.x, r.y, 7f * dp, glowPaint)
            corePaint.alpha = (255f * ga).toInt()
            canvas.drawCircle(r.x, r.y, 2.4f * dp, corePaint)
        }
    }

    private fun drawBanner(canvas: Canvas) {
        if (bannerText.isBlank() || mode != Mode.CELEBRATION) return
        val tIn = (clock / 0.55f).coerceIn(0f, 1f)
        val scale = easeOutBack(tIn)
        val out = ((clock - (celebDuration - 0.6f)) / 0.6f).coerceIn(0f, 1f)
        val alpha = (1f - out) * min(1f, tIn * 2f)
        if (alpha <= 0.01f) return

        textPaint.textSize = baseTextSize
        var tw = textPaint.measureText(bannerText)
        val maxW = vw - 56f * dp
        if (tw > maxW) {
            textPaint.textSize = baseTextSize * maxW / tw
            tw = maxW
        }
        val fm = textPaint.fontMetrics
        val th = fm.descent - fm.ascent
        val cx = vw / 2f
        val cy = vh * bannerTopFraction
        val padH = 20f * dp
        val padV = 12f * dp
        bannerRect.set(cx - tw / 2f - padH, cy - th / 2f - padV, cx + tw / 2f + padH, cy + th / 2f + padV)
        val rad = bannerRect.height() / 2f

        canvas.save()
        canvas.scale(scale, scale, cx, cy)

        val pulse = 0.5f + 0.5f * sin(clock * 6f)
        pillGlow.strokeWidth = (3f + 3f * pulse) * dp
        pillGlow.alpha = ((50f + 50f * pulse) * alpha).toInt()
        canvas.drawRoundRect(bannerRect, rad, rad, pillGlow)

        pillPaint.alpha = (235f * alpha).toInt()
        canvas.drawRoundRect(bannerRect, rad, rad, pillPaint)
        pillStroke.alpha = (255f * alpha).toInt()
        canvas.drawRoundRect(bannerRect, rad, rad, pillStroke)

        textPaint.alpha = (255f * alpha).toInt()
        canvas.drawText(bannerText, cx, cy - (fm.ascent + fm.descent) / 2f, textPaint)
        canvas.restore()
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode != Mode.IDLE) startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val MAX_PARTICLES = 1400
        private const val MAX_ROCKETS = 10
        private const val MAX_FLASHES = 12

        private const val KIND_SPARK = 0
        private const val KIND_CONFETTI = 1
        private const val KIND_CRACKLE = 2

        private const val CUE_ROCKET = 0
        private const val CUE_POPPER_L = 1
        private const val CUE_POPPER_R = 2

        private const val GOLDEN = 2.3999632f
        private val TWO_PI = (2.0 * PI).toFloat()

        private val GOLD = Color.parseColor("#FBBF24")
        private val EMBER = Color.parseColor("#FB923C")
        private val WILLOW_GOLD = Color.parseColor("#FFD27A")
        private val SILVER = Color.parseColor("#E0F2FE")
        private val PINK = Color.parseColor("#F472B6")
        private val ROSE = Color.parseColor("#FF4D6D")

        private val shellColors = intArrayOf(
            Color.parseColor("#FBBF24"),
            Color.parseColor("#22D3EE"),
            Color.parseColor("#F472B6"),
            Color.parseColor("#5CF29B"),
            Color.parseColor("#FB7185"),
            Color.parseColor("#A78BFA"),
            Color.parseColor("#60A5FA"),
            Color.parseColor("#FB923C")
        )

        private val confettiColors = intArrayOf(
            Color.parseColor("#FBBF24"),
            Color.parseColor("#22D3EE"),
            Color.parseColor("#F472B6"),
            Color.parseColor("#5CF29B"),
            Color.parseColor("#FB7185"),
            Color.parseColor("#A78BFA"),
            Color.parseColor("#60A5FA"),
            Color.WHITE
        )
    }
}