package com.vasant.cab

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Synthesizes crisp rising/falling chimes for ON/OFF state changes without external audio files. */
object SoundChime {
    private const val SAMPLE_RATE = 44_100
    @Volatile private var chiming = false
    private var pcmOn: ShortArray? = null
    private var pcmOff: ShortArray? = null
    private var pcmAccept: ShortArray? = null

    fun playToggle(active: Boolean) {
        playAsync(if (active) 1 else 0)
    }

    fun playAccepted() {
        playAsync(2)
    }

    private fun playAsync(kind: Int) {
        if (chiming) return
        chiming = true
        Thread({
            var track: AudioTrack? = null
            try {
                val samples = synchronized(this) {
                    when (kind) {
                        1 -> pcmOn ?: renderChime(doubleArrayOf(523.25, 659.25, 783.99, 1046.5), 110).also { pcmOn = it }
                        2 -> pcmAccept ?: renderChime(doubleArrayOf(659.25, 880.0, 1174.66), 95).also { pcmAccept = it }
                        else -> pcmOff ?: renderChime(doubleArrayOf(783.99, 622.25, 523.25, 392.0), 110).also { pcmOff = it }
                    }
                }
                val bytes = samples.size * 2
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(samples, 0, samples.size)
                track.play()
                val durationMs = (samples.size * 1000L) / SAMPLE_RATE + 80L
                Thread.sleep(durationMs)
            } catch (_: Throwable) {
            } finally {
                runCatching { track?.release() }
                chiming = false
            }
        }, "rh-chime").start()
    }

    private fun renderChime(notes: DoubleArray, stepMs: Int): ShortArray {
        val totalMs = notes.size * stepMs + 360
        val totalSamples = ((totalMs.toLong() * SAMPLE_RATE) / 1000L).toInt()
        val mix = DoubleArray(totalSamples)
        val noteLen = ((420L * SAMPLE_RATE) / 1000L).toInt()
        for (idx in notes.indices) {
            val start = ((idx.toLong() * stepMs * SAMPLE_RATE) / 1000L).toInt()
            val freq = notes[idx]
            for (i in 0 until noteLen) {
                val pos = start + i
                if (pos >= totalSamples) break
                val t = i.toDouble() / SAMPLE_RATE
                val env = if (t < 0.015) {
                    1e-4 * 1500.0.pow(t / 0.015)
                } else {
                    0.16 * 1e-3.pow((t - 0.015) / 0.39)
                }
                val harmonic = sin(2.0 * Math.PI * freq * t) + 0.35 * sin(2.0 * Math.PI * (freq * 2.0) * t)
                mix[pos] += env * harmonic
            }
        }
        return ShortArray(totalSamples) { i ->
            (mix[i] * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
        }
    }
}

/** Circular draggable TYPE_ACCESSIBILITY_OVERLAY floating app icon button (matches Xacceptor FloatButton). */
class FloatingOverlayController(
    private val ctx: Context,
    private val standaloneOverlay: Boolean = false
) {
    private val ui = Handler(Looper.getMainLooper())
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private val sp = ctx.getSharedPreferences("turbo_settings", Context.MODE_PRIVATE)

    private var dotView: DotView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var added = false
    private var anim: ValueAnimator? = null
    private var lastToast: Toast? = null
    private var acceptedBadgeUntil = 0L
    private var popupView: View? = null
    private var dismissPopupRunnable: Runnable? = null
    private var lastAcceptedPopupRideId = -1L
    private var lastAcceptedPopupAt = 0L

    init {
        controllerInstances.add(this)
    }

    @Volatile private var gx0 = 0
    @Volatile private var gy0 = 0
    @Volatile private var gx1 = 0
    @Volatile private var gy1 = 0
    @Volatile private var tapHideUntil = 0L

    fun onServiceAttached() {
        controllerInstances.toList().forEach { other ->
            if (other !== this) other.detachBlocking()
        }
        controllerInstances.add(this)
        current = this
        ui.post { update() }
    }

    fun onServiceDetached() {
        if (Looper.myLooper() == Looper.getMainLooper()) detachInternal()
        else ui.postAtFrontOfQueue { detachInternal() }
    }

    /** Removes this controller's WindowManager view before another controller is allowed to attach. */
    private fun detachBlocking() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachInternal()
            return
        }
        val done = CountDownLatch(1)
        ui.postAtFrontOfQueue {
            try { detachInternal() } finally { done.countDown() }
        }
        runCatching { done.await(500L, TimeUnit.MILLISECONDS) }
    }

    private fun detachInternal() {
        dismissPopupInternal()
        removeViewInternal()
        if (current === this) current = null
        controllerInstances.remove(this)
    }

    fun notifyAccepted() {
        acceptedBadgeUntil = SystemClock.uptimeMillis() + 90_000L
        SoundChime.playAccepted()
        ui.post {
            update()
        }
    }

    fun showAcceptedPopup(
        appLabel: String,
        fare: Double,
        pickupKm: Double,
        tripKm: Double,
        speedMs: Long,
        pickupAddr: String? = null,
        dropAddr: String? = null,
        rideId: Long = -1L
    ) {
        ui.post {
            showAcceptedPopupInternal(appLabel, fare, pickupKm, tripKm, speedMs, pickupAddr, dropAddr, rideId)
        }
    }

    private fun showAcceptedPopupInternal(
        appLabel: String,
        fare: Double,
        pickupKm: Double,
        tripKm: Double,
        speedMs: Long,
        pickupAddr: String? = null,
        dropAddr: String? = null,
        rideId: Long = -1L
    ) {
        val manager = wm ?: return
        val now = SystemClock.uptimeMillis()
        if (rideId > 0L && rideId == lastAcceptedPopupRideId && now - lastAcceptedPopupAt < 30_000L) {
            return
        }
        if (rideId > 0L) {
            lastAcceptedPopupRideId = rideId
            lastAcceptedPopupAt = now
        }
        dismissPopupInternal()

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14f), px(12f), px(14f), px(12f))
            elevation = px(14f).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = px(18f).toFloat()
                setColor(0xFA0B2419.toInt())
                setStroke(px(2f), 0xFF22C55E.toInt())
            }
        }

        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val badgeSize = px(40f)
        val badge = TextView(ctx).apply {
            text = "✓"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF16A34A.toInt())
            }
        }
        topRow.addView(badge, LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
            marginEnd = px(12f)
        })

        val headerCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val tag = TextView(ctx).apply {
            text = "TRIP CONFIRMED · ${appLabel.uppercase(Locale.ROOT)}"
            textSize = 11f
            setTextColor(0xFF4ADE80.toInt())
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
        }
        val headline = TextView(ctx).apply {
            text = if (fare > 0.0) "Trip Accepted! ₹${fare.toInt()}" else "Trip Accepted!"
            textSize = 19f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
        }
        headerCol.addView(tag)
        headerCol.addView(headline)
        topRow.addView(headerCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val closeBtnSize = px(34f)
        val closeBtn = TextView(ctx).apply {
            text = "✕"
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            contentDescription = "Close popup"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x33FFFFFF)
                setStroke(px(1f), 0x55FFFFFF)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                dismissPopupAnimated()
            }
        }
        topRow.addView(closeBtn, LinearLayout.LayoutParams(closeBtnSize, closeBtnSize).apply {
            marginStart = px(8f)
        })
        card.addView(topRow)

        val cleanPickup = pickupAddr?.trim().orEmpty()
        val cleanDrop = dropAddr?.trim().orEmpty()
        val routeBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(10f), px(8f), px(10f), px(8f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = px(12f).toFloat()
                setColor(0x80103322.toInt())
                setStroke(px(1f), 0x4022C55E)
            }
        }
        val pickupLine = TextView(ctx).apply {
            text = "🟢 Pickup: ${cleanPickup.ifEmpty { "Pickup location" }}"
            textSize = 12.5f
            setTextColor(0xFFF8FAFC.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val dropLine = TextView(ctx).apply {
            text = "🔴 Drop: ${cleanDrop.ifEmpty { "Drop location" }}"
            textSize = 12.5f
            setTextColor(0xFFE2E8F0.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        routeBox.addView(pickupLine)
        routeBox.addView(dropLine, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = px(4f) })
        card.addView(routeBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = px(10f) })

        val bottomRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val parts = ArrayList<String>(3)
        if (pickupKm >= 0.0) parts.add("${String.format(Locale.US, "%.1f", pickupKm)} km pickup")
        if (tripKm > 0.0) parts.add("${String.format(Locale.US, "%.1f", tripKm)} km trip")
        if (speedMs > 0L) parts.add("⚡ ${speedMs}ms")
        val sub = TextView(ctx).apply {
            text = parts.joinToString(" · ").ifEmpty { "Confirmed · Saved to Rides" }
            textSize = 11.5f
            setTextColor(0xFFCBD5E1.toInt())
        }
        val dragHint = TextView(ctx).apply {
            text = "⠿ Move"
            textSize = 10.5f
            setTextColor(0xFF86EFAC.toInt())
        }
        bottomRow.addView(sub, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bottomRow.addView(dragHint)
        card.addView(bottomRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = px(8f) })

        val dm = screenMetrics()
        val maxWidth = minOf(dm.widthPixels - px(24f), px(420f))
        val params = WindowManager.LayoutParams(
            maxWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((dm.widthPixels - maxWidth) / 2).coerceAtLeast(0)
            y = px(56f)
        }

        val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        card.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > slop) {
                        dragging = true
                    }
                    if (dragging) {
                        val metrics = screenMetrics()
                        val w = v.width.takeIf { it > 0 } ?: maxWidth
                        val h = v.height.takeIf { it > 0 } ?: px(170f)
                        val maxX = max(0, metrics.widthPixels - w)
                        val minY = px(20f)
                        val maxY = max(minY, metrics.heightPixels - h - px(20f))
                        params.x = (startX + dx).roundToInt().coerceIn(0, maxX)
                        params.y = (startY + dy).roundToInt().coerceIn(minY, maxY)
                        runCatching { wm?.updateViewLayout(v, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }

        runCatching {
            manager.addView(card, params)
            popupView = card
            if (Helper.animDisabledWanted()) {
                card.alpha = 1f
                card.translationY = 0f
            } else {
                card.alpha = 0f
                card.translationY = -px(28f).toFloat()
                card.animate().alpha(1f).translationY(0f).setDuration(240L).start()
            }
        }
    }

    private fun dismissPopupAnimated() {
        val v = popupView ?: return
        dismissPopupRunnable?.let { ui.removeCallbacks(it) }
        dismissPopupRunnable = null
        if (Helper.animDisabledWanted()) {
            dismissPopupInternal()
            return
        }
        v.animate().alpha(0f).translationY(-px(24f).toFloat()).setDuration(180L).withEndAction {
            dismissPopupInternal()
        }.start()
    }

    private fun dismissPopupInternal() {
        dismissPopupRunnable?.let { ui.removeCallbacks(it) }
        dismissPopupRunnable = null
        val v = popupView ?: return
        popupView = null
        runCatching { wm?.removeViewImmediate(v) }
    }

    fun refresh() {
        ui.post { update() }
    }

    private fun isLiveActive(): Boolean =
        TurboRuntime.enabled && !TurboRuntime.pause && !offByCircle

    private fun shouldAttach(): Boolean {
        if (!standaloneOverlay && !TurboRuntime.accessibilityConnected) return false
        if (!AuthSession.isLoggedIn(ctx)) return false
        if (appVisible) return false
        if (standaloneOverlay) return true
        if (TurboRuntime.upiSafetyPaused) return false
        if (activeRide) return false
        return (TurboRuntime.enabled && !TurboRuntime.pause) || offByCircle
    }

    private fun isTemporarilyHidden(): Boolean {
        val now = SystemClock.uptimeMillis()
        return now < tapHideUntil || now < cardHideUntil
    }

    fun update() {
        if (acceptedBadgeUntil > 0L && SystemClock.uptimeMillis() > acceptedBadgeUntil) {
            acceptedBadgeUntil = 0L
        }
        if (!shouldAttach()) {
            removeViewInternal()
            return
        }
        if (!added) {
            addViewInternal()
        }
        val view = dotView ?: return
        val desiredVisibility = if (isTemporarilyHidden()) View.GONE else View.VISIBLE
        if (view.visibility != desiredVisibility) {
            view.visibility = desiredVisibility
        }
        if (desiredVisibility == View.VISIBLE) {
            view.invalidate()
        }
    }

    private fun px(dp: Float): Int = (dp * ctx.resources.displayMetrics.density).roundToInt()

    private fun screenMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        runCatching {
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
        }.onFailure {
            dm.setTo(ctx.resources.displayMetrics)
        }
        if (dm.widthPixels <= 0) dm.setTo(ctx.resources.displayMetrics)
        return dm
    }

    private fun clampY(y: Int, dm: DisplayMetrics, size: Int): Int {
        val minY = (dm.heightPixels * 0.12f).roundToInt()
        val maxY = max(minY, (dm.heightPixels * 0.78f).roundToInt() - size)
        return y.coerceIn(minY, maxY)
    }

    private fun addViewInternal() {
        if (added || wm == null) return
        val view = dotView ?: DotView(ctx).also { dotView = it }
        val size = px(72f)
        val dm = screenMetrics()
        val rightEdge = sp.getBoolean("dot_right", true)
        val yFrac = sp.getFloat("dot_y_frac", 0.42f)
        lp = WindowManager.LayoutParams(
            size,
            size,
            if (standaloneOverlay) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (rightEdge) dm.widthPixels - size else 0
            y = clampY((yFrac * dm.heightPixels).roundToInt(), dm, size)
        }
        val manager = wm ?: return
        runCatching {
            manager.addView(view, lp)
            added = true
            markBounds()
        }
    }

    private fun removeViewInternal() {
        if (!added) return
        added = false
        gx0 = 0; gy0 = 0; gx1 = 0; gy1 = 0
        anim?.cancel()
        runCatching { dotView?.let { wm?.removeViewImmediate(it) } }
    }

    private fun markBounds() {
        val params = lp
        if (!added || params == null) {
            gx0 = 0; gy0 = 0; gx1 = 0; gy1 = 0
            return
        }
        val pad = px(12f)
        val statusBarH = runCatching {
            val resId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) ctx.resources.getDimensionPixelSize(resId) else 0
        }.getOrDefault(0)
        gx0 = max(0, params.x - pad)
        gy0 = max(0, params.y - pad)
        gx1 = params.x + params.width + pad
        gy1 = params.y + params.height + pad + statusBarH
    }

    private fun clearForTapInternal(x: Int, y: Int) {
        if (!added || dotView?.visibility != View.VISIBLE || gx1 == 0 || x < gx0 || x > gx1 || y < gy0 || y > gy1) return
        tapHideUntil = SystemClock.uptimeMillis() + 3500L
        ui.postDelayed({ update() }, 3600L)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            update()
            return
        }
        val latch = CountDownLatch(1)
        ui.postAtFrontOfQueue {
            try {
                update()
            } finally {
                latch.countDown()
            }
        }
        runCatching {
            latch.await(12L, TimeUnit.MILLISECONDS)
        }
    }

    private fun snapToEdge() {
        val params = lp ?: return
        val dm = screenMetrics()
        val size = params.width
        val toRight = params.x + size / 2 > dm.widthPixels / 2
        val targetX = if (toRight) dm.widthPixels - size else 0
        params.y = clampY(params.y, dm, size)
        anim?.cancel()
        if (Helper.animDisabledWanted()) {
            params.x = targetX
            if (added && dotView != null) {
                runCatching { wm?.updateViewLayout(dotView, params) }
                markBounds()
            }
            sp.edit().putBoolean("dot_right", toRight)
                .putFloat("dot_y_frac", params.y.toFloat() / max(1, dm.heightPixels)).apply()
            return
        }
        anim = ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 180L
            addUpdateListener { va ->
                if (added && dotView != null) {
                    params.x = va.animatedValue as Int
                    runCatching { wm?.updateViewLayout(dotView, params) }
                    markBounds()
                }
            }
            start()
        }
        sp.edit()
            .putBoolean("dot_right", toRight)
            .putFloat("dot_y_frac", params.y.toFloat() / max(1, dm.heightPixels))
            .apply()
    }

    private fun onTapToggle() {
        if (standaloneOverlay) {
            if (!AuthSession.hasPro(ctx)) {
                toast("RideHelper Pro activation is required to turn Turbo on.")
                return
            }
            val currentlyOff = !TurboRuntime.enabled || TurboRuntime.pause || offByCircle
            if (currentlyOff) {
                TurboRuntime.enabled = true
                TurboRuntime.pause = false
                TurboRuntime.upiSafetyPaused = false
                offByCircle = false
                TurboRuntime.save(ctx)
                SoundChime.playToggle(true)
                toast("RideHelper ON (RT)")
                TripAccessibilityService.reclaimOverlay(ctx)
            } else {
                TurboRuntime.enabled = true
                TurboRuntime.pause = true
                TurboRuntime.upiSafetyPaused = false
                offByCircle = true
                TurboRuntime.save(ctx)
                SoundChime.playToggle(false)
                toast("RideHelper OFF — engine paused")
                refresh()
            }
            dotView?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            return
        }
        if (!TurboRuntime.enabled || TurboRuntime.pause) {
            if (!AuthSession.hasPro(ctx)) {
                toast("RideHelper Pro activation is required to turn Turbo on.")
                return
            }
            TurboRuntime.enabled = true
            TurboRuntime.pause = false
            TurboRuntime.upiSafetyPaused = false
            offByCircle = false
            TurboRuntime.save(ctx)
            SoundChime.playToggle(true)
            toast(
                if (HelperTap.available()) "RideHelper ON (RT)"
                else "RideHelper ON"
            )
        } else {
            TurboRuntime.pause = true
            offByCircle = true
            // The floating RT icon pauses Ride Helper only. Do not turn the
            // Accessibility service off here: on devices without
            // WRITE_SECURE_SETTINGS that causes a settings-page jump and the
            // recurring "turn Accessibility on" alert when RT is enabled again.
            TurboRuntime.upiSafetyPaused = false
            TurboRuntime.save(ctx)
            // Keep one accessibility-owned icon in OFF state; never create a
            // second application overlay for the same RT control.
            refresh()
            SoundChime.playToggle(false)
            toast("RideHelper OFF — engine paused")
        }
        dotView?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        refresh()
    }

    private fun openMainApp() {
        runCatching {
            ctx.startActivity(
                Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    }

    private fun toast(msg: String) {
        runCatching {
            lastToast?.cancel()
            lastToast = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).also { it.show() }
        }
    }

    private inner class DotView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val clipPath = Path()
        private val grayFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        private val iconBitmap: Bitmap? = runCatching {
            BitmapFactory.decodeResource(context.resources, R.drawable.icon)
        }.getOrNull()
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private var pressed = false
        private var longFired = false

        private val longPress = Runnable {
            longFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            openMainApp()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val params = lp ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    pressed = true
                    longFired = false
                    anim?.cancel()
                    postDelayed(longPress, 600L)
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragging = true
                        removeCallbacks(longPress)
                    }
                    if (dragging) {
                        params.x = startX + dx.roundToInt()
                        params.y = startY + dy.roundToInt()
                        runCatching { wm?.updateViewLayout(this, params) }
                        markBounds()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPress)
                    pressed = false
                    if (dragging) {
                        snapToEdge()
                    } else if (!longFired) {
                        onTapToggle()
                    }
                    invalidate()
                }
                MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPress)
                    pressed = false
                    if (dragging) snapToEdge()
                    invalidate()
                }
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            val active = isLiveActive()
            val blocked = active && TurboRuntime.lastError == "Ola requires Developer Options off"
            val d = resources.displayMetrics.density
            val cx = width / 2f
            val cy = height / 2f - 2f * d
            val radius = 26f * d * if (pressed && !dragging) 0.94f else 1.0f

            // Drop shadow
            paint.style = Paint.Style.FILL
            paint.color = 0x55000000
            canvas.drawCircle(cx, cy + 2.5f * d, radius + 2f * d, paint)

            // Dark circular base
            paint.color = 0xFF14181F.toInt()
            canvas.drawCircle(cx, cy, radius, paint)

            // Outer active/pause ring
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f * d
            paint.color = when {
                blocked -> 0xFFF5B91B.toInt()
                active -> 0xFF22D36B.toInt()
                else -> 0xFF6E737D.toInt()
            }
            canvas.drawCircle(cx, cy, radius - 1.5f * d, paint)

            // Circular clipped app icon
            iconBitmap?.let { bmp ->
                val iconR = radius - 5.5f * d
                val dst = RectF(cx - iconR, cy - iconR, cx + iconR, cy + iconR)
                val save = canvas.save()
                clipPath.reset()
                clipPath.addCircle(cx, cy, iconR, Path.Direction.CW)
                canvas.clipPath(clipPath)
                imgPaint.colorFilter = if (active) null else grayFilter
                imgPaint.alpha = if (active) 255 else 155
                canvas.drawBitmap(bmp, null, dst, imgPaint)
                canvas.restoreToCount(save)
            }

            // Bottom compact ON / OFF pill
            val label = when {
                blocked -> "DEV"
                active -> if (HelperTap.available()) "RT" else "ON"
                else -> "OFF"
            }
            paint.style = Paint.Style.FILL
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.textSize = 9f * d
            val tagW = paint.measureText(label) + 10f * d
            val tagH = 13.5f * d
            val tagTop = cy + radius - 6.5f * d
            val tagRect = RectF(cx - tagW / 2f, tagTop, cx + tagW / 2f, tagTop + tagH)
            paint.color = when {
                blocked -> 0xFFF5B91B.toInt()
                active -> 0xFF22D36B.toInt()
                else -> 0xFF4B505A.toInt()
            }
            canvas.drawRoundRect(tagRect, 6f * d, 6f * d, paint)
            paint.color = if (active || blocked) 0xFF0B1F13.toInt() else 0xFFFFFFFF.toInt()
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, cx, tagRect.bottom - 3.2f * d, paint)

            // Top-right green checkmark badge after an accepted ride
            if (acceptedBadgeUntil > SystemClock.uptimeMillis()) {
                val br = 9f * d
                val bx = cx + radius * 0.72f
                val by = cy - radius * 0.72f
                paint.style = Paint.Style.FILL
                paint.color = 0xFF14181F.toInt()
                canvas.drawCircle(bx, by, br + 2f * d, paint)
                paint.color = 0xFF22D36B.toInt()
                canvas.drawCircle(bx, by, br, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.2f * d
                paint.strokeCap = Paint.Cap.ROUND
                paint.color = 0xFF0B1F13.toInt()
                canvas.drawLine(bx - 3.6f * d, by + 0.3f * d, bx - 0.8f * d, by + 3.2f * d, paint)
                canvas.drawLine(bx - 0.8f * d, by + 3.2f * d, bx + 4.2f * d, by - 2.6f * d, paint)
            }
        }
    }

    companion object {
        private val controllerInstances = java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap<FloatingOverlayController, Boolean>())
        )
        @Volatile private var current: FloatingOverlayController? = null
        @Volatile private var appVisible = false
        @Volatile private var targetDriverAppForeground = false
        @Volatile private var offByCircle = false
        @Volatile private var cardHideUntil = 0L
        @Volatile private var activeRide = false

        fun setTargetDriverAppForeground(isTarget: Boolean) {
            if (targetDriverAppForeground == isTarget) return
            targetDriverAppForeground = isTarget
            current?.refresh()
        }

        fun setAppVisible(visible: Boolean) {
            appVisible = visible
            if (visible) offByCircle = false
            current?.refresh()
        }

        fun isAppVisible(): Boolean = appVisible

        fun refreshNow() {
            current?.refresh()
        }

        fun showStandalone(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !android.provider.Settings.canDrawOverlays(context)
            ) return
            FloatingOverlayController(context.applicationContext, standaloneOverlay = true).onServiceAttached()
        }

        fun clearPausedBadge() {
            offByCircle = false
            current?.refresh()
        }

        fun notifyRideAccepted() {
            current?.notifyAccepted()
        }

        fun showRideAcceptedPopup(
            appLabel: String,
            fare: Double,
            pickupKm: Double,
            tripKm: Double,
            speedMs: Long,
            pickupAddr: String? = null,
            dropAddr: String? = null,
            rideId: Long = -1L
        ) {
            current?.showAcceptedPopup(appLabel, fare, pickupKm, tripKm, speedMs, pickupAddr, dropAddr, rideId)
        }

        fun clearForTap(x: Int, y: Int) {
            current?.clearForTapInternal(x, y)
        }

        fun noteCardSeen() {
            cardHideUntil = SystemClock.uptimeMillis() + 2500L
            current?.let { ctrl ->
                ctrl.ui.postAtFrontOfQueue { ctrl.update() }
                ctrl.ui.postDelayed({ ctrl.update() }, 2600L)
            }
        }

        fun setActiveRide(active: Boolean) {
            if (activeRide == active) return
            activeRide = active
            current?.refresh()
        }

        /** Immediately hides all floating overlay windows without waiting for asynchronous service unbind. */
        fun pauseForUpi() {
            current?.let { ctrl ->
                ctrl.ui.postAtFrontOfQueue {
                    ctrl.dismissPopupInternal()
                    ctrl.removeViewInternal()
                }
            }
        }
    }
}
