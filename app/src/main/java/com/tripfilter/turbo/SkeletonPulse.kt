package com.vasant.cab

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import java.util.Collections
import java.util.WeakHashMap

/**
 * Shared 60fps skeleton shimmer controller using wall-clock uptime so skeleton placeholders
 * pulse smoothly across all tabs even when system animator duration scale is disabled.
 */
object SkeletonPulse {
    private val handler = Handler(Looper.getMainLooper())
    private val active = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private var running = false
    private var startMs = 0L

    private val frameTick = object : Runnable {
        override fun run() {
            if (!running || active.isEmpty()) {
                running = false
                return
            }
            val elapsed = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(0L)
            val wave = (kotlin.math.sin((elapsed % 1_100L) / 1_100.0 * Math.PI * 2.0) + 1.0) * 0.5
            val alpha = 0.34f + wave.toFloat() * 0.54f
            for (v in active) {
                if (v.visibility == View.VISIBLE) {
                    v.alpha = alpha
                }
            }
            handler.postDelayed(this, 24L)
        }
    }

    fun setVisible(view: View?, visible: Boolean) {
        if (view == null) return
        if (visible) {
            if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
            active.add(view)
            if (!running) {
                running = true
                startMs = SystemClock.uptimeMillis()
                handler.removeCallbacks(frameTick)
                handler.post(frameTick)
            }
        } else {
            active.remove(view)
            view.alpha = 1f
            if (view.visibility != View.GONE) view.visibility = View.GONE
            if (active.isEmpty()) {
                running = false
                handler.removeCallbacks(frameTick)
            }
        }
    }

    fun clearAll() {
        running = false
        handler.removeCallbacks(frameTick)
        active.forEach { it.alpha = 1f }
        active.clear()
    }
}
