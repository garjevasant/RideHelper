package com.vasant.cab

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import com.vasant.cab.databinding.ActivityLoginBinding

/** Small motion helpers for the login screen. Touches no auth logic. */
object LoginUiEffects {

    fun playEntrance(b: ActivityLoginBinding) {
        val dp = b.root.resources.displayMetrics.density
        b.loginBrandBlock.apply {
            alpha = 0f
            translationY = -24 * dp
            animate().alpha(1f).translationY(0f).setDuration(600)
                .setInterpolator(DecelerateInterpolator()).start()
        }
        b.loginSheet.apply {
            alpha = 0f
            translationY = 90 * dp
            animate().alpha(1f).translationY(0f).setStartDelay(150).setDuration(650)
                .setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
        listOf(b.loginChipRow, b.googleLoginButton, b.loginFooterNote).forEachIndexed { i, v ->
            v.alpha = 0f
            v.animate().alpha(1f).setStartDelay(380L + i * 90L).setDuration(350).start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun pressable(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(160)
                        .setInterpolator(OvershootInterpolator()).start()
            }
            false // let the normal click through
        }
    }
}
