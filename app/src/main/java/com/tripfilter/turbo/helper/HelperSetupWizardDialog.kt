package com.vasant.cab

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.transition.TransitionManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.google.android.material.button.MaterialButton
import java.lang.ref.WeakReference

/**
 * Animated step-by-step guided setup wizard for RideHelper's Real-Touch Trigger Engine.
 * Automatically tracks completion across steps, highlights system settings targets,
 * and auto-enables "Disable ADB authorization timeout" right after Wireless Debugging pairs.
 */
object HelperSetupWizardDialog {

    private var activeDialogRef: WeakReference<Dialog>? = null
    private var activeHostRef: WeakReference<HostCallbacks>? = null
    private var activeRenderFn: (() -> Unit)? = null
    private var heroPulseAnimX: ObjectAnimator? = null
    private var heroPulseAnimY: ObjectAnimator? = null
    private var ctaPulseAnim: ObjectAnimator? = null
    private var lastDoneStepIds: Set<String> = emptySet()
    private var adbTimeoutAttemptedForPair = false
    private var autoCloseScheduled = false
    private val wizardHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var autoCloseRunnable: Runnable? = null

    interface HostCallbacks {
        fun isAccessibilityServiceEnabled(): Boolean
        fun openAccessibilityGuide()
        fun openRestrictedSettingsGuide()
        fun openDeveloperOptionsGuide(settingKey: String = "", targetLabels: List<String> = emptyList())
        fun onPairingPrompted()
        fun onWizardStateSynced()
        fun onWizardAllDone() {}
    }

    private data class WizardStep(
        val id: String,
        val title: String,
        val desc: String,
        val ctaLabel: String,
        val done: Boolean,
        val doneBadge: String,
        val extraBtnLabel: String? = null,
        val onExtraClick: (() -> Unit)? = null,
        val onAction: () -> Unit
    )

    fun isShowing(): Boolean = activeDialogRef?.get()?.isShowing == true

    fun refreshIfShowing() {
        if (!isShowing()) return
        runCatching { activeRenderFn?.invoke() }
    }

    fun show(activity: ComponentActivity, host: HostCallbacks) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching { activeDialogRef?.get()?.dismiss() }

        val dialog = Dialog(activity)
        activeDialogRef = WeakReference(dialog)
        activeHostRef = WeakReference(host)
        lastDoneStepIds = emptySet()
        adbTimeoutAttemptedForPair = false
        autoCloseScheduled = false
        autoCloseRunnable?.let { wizardHandler.removeCallbacks(it) }
        autoCloseRunnable = null

        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_helper_setup_wizard)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        val dm = activity.resources.displayMetrics
        dialog.window?.setLayout(
            (dm.widthPixels * 0.94f).toInt(),
            (dm.heightPixels * 0.86f).toInt().coerceAtMost((680 * dm.density).toInt())
        )

        val closeBtn = dialog.findViewById<ImageButton>(R.id.wizardCloseBtn)
        val refreshBadge = dialog.findViewById<TextView>(R.id.wizardRefreshBadge)
        val progressRing = dialog.findViewById<ProgressBar>(R.id.wizardProgressRing)
        val heroIcon = dialog.findViewById<ImageView>(R.id.wizardHeroIcon)
        val stepCountText = dialog.findViewById<TextView>(R.id.wizardStepCountText)
        val doneHeadline = dialog.findViewById<TextView>(R.id.wizardDoneHeadline)
        val scrollView = dialog.findViewById<ScrollView>(R.id.wizardScrollView)
        val stepsContainer = dialog.findViewById<LinearLayout>(R.id.wizardStepsContainer)
        val footerBtn = dialog.findViewById<MaterialButton>(R.id.wizardFooterBtn)

        heroPulseAnimX = ObjectAnimator.ofFloat(heroIcon, View.SCALE_X, 1f, 1.12f, 1f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        heroPulseAnimY = ObjectAnimator.ofFloat(heroIcon, View.SCALE_Y, 1f, 1.12f, 1f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        val render = {
            if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                val steps = buildSteps(activity, host)
                val total = steps.size
                val doneCount = steps.count { it.done }
                val activeIndex = steps.indexOfFirst { !it.done }
                val allDone = activeIndex < 0

                // Auto-enable ADB authorization timeout once Wireless Debugging is paired/connected
                val pairedNow = Helper.paired() || HelperTap.available()
                if (pairedNow && !Helper.isAdbAuthTimeoutDisabled(activity) && !adbTimeoutAttemptedForPair) {
                    adbTimeoutAttemptedForPair = true
                    Helper.ensureAdbAuthTimeoutDisabledAsync(activity) { succeeded ->
                        if (succeeded && isShowing()) {
                            refreshIfShowing()
                        }
                    }
                }

                // Animate progress ring smoothly
                val targetProgress = if (total > 0) (doneCount * 1000) / total else 0
                ObjectAnimator.ofInt(progressRing, "progress", progressRing.progress, targetProgress).apply {
                    duration = 420L
                    interpolator = AccelerateDecelerateInterpolator()
                    start()
                }

                stepCountText.text = if (allDone) {
                    activity.getString(R.string.wizard_all_ready, total)
                } else {
                    activity.getString(R.string.wizard_subtitle_fmt, activeIndex + 1, total)
                }
                doneHeadline.text = activity.getString(R.string.wizard_progress_fmt, doneCount, total)

                if (allDone) {
                    footerBtn.text = activity.getString(R.string.wizard_btn_finish)
                    footerBtn.setOnClickListener {
                        autoCloseRunnable?.let { wizardHandler.removeCallbacks(it) }
                        if (!HelperTap.available()) Helper.start(activity)
                        host.onWizardAllDone()
                        dialog.dismiss()
                    }
                    if (!autoCloseScheduled) {
                        autoCloseScheduled = true
                        val closeTask = Runnable {
                            if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                                host.onWizardAllDone()
                                runCatching { dialog.dismiss() }
                            }
                        }
                        autoCloseRunnable = closeTask
                        wizardHandler.postDelayed(closeTask, 2_000L)
                    }
                } else {
                    autoCloseScheduled = false
                    autoCloseRunnable?.let { wizardHandler.removeCallbacks(it) }
                    autoCloseRunnable = null
                    footerBtn.text = activity.getString(R.string.wizard_btn_refresh)
                    footerBtn.setOnClickListener {
                        Helper.tryAutoEnableUsbAndWirelessAsync(activity) {
                            refreshIfShowing()
                            host.onWizardStateSynced()
                        }
                    }
                }

                runCatching { TransitionManager.beginDelayedTransition(stepsContainer) }
                ctaPulseAnim?.cancel()
                ctaPulseAnim = null

                val currentDoneIds = steps.filter { it.done }.map { it.id }.toSet()
                val newlyCompleted = currentDoneIds - lastDoneStepIds
                lastDoneStepIds = currentDoneIds

                stepsContainer.removeAllViews()
                var activeCardTopView: View? = null
                val density = activity.resources.displayMetrics.density

                steps.forEachIndexed { idx, step ->
                    val isActive = idx == activeIndex
                    val isLocked = !step.done && idx > activeIndex && activeIndex >= 0
                    val rowView = createStepRow(
                        activity = activity,
                        index = idx,
                        total = total,
                        step = step,
                        isActive = isActive,
                        isLocked = isLocked,
                        activeStepNumber = if (activeIndex >= 0) activeIndex + 1 else total,
                        popAnimate = step.id in newlyCompleted,
                        density = density
                    )
                    if (isActive) activeCardTopView = rowView
                    stepsContainer.addView(rowView)
                }

                activeCardTopView?.let { targetView ->
                    scrollView.post {
                        runCatching {
                            scrollView.smoothScrollTo(0, (targetView.top - (24 * density).toInt()).coerceAtLeast(0))
                        }
                    }
                }
            }
        }

        activeRenderFn = render
        closeBtn.setOnClickListener { dialog.dismiss() }
        refreshBadge.setOnClickListener {
            refreshBadge.animate().rotationBy(360f).setDuration(380L).start()
            Helper.tryAutoEnableUsbAndWirelessAsync(activity) {
                render()
                host.onWizardStateSynced()
            }
        }

        dialog.setOnDismissListener {
            autoCloseRunnable?.let { wizardHandler.removeCallbacks(it) }
            autoCloseRunnable = null
            autoCloseScheduled = false
            heroPulseAnimX?.cancel()
            heroPulseAnimY?.cancel()
            ctaPulseAnim?.cancel()
            heroPulseAnimX = null
            heroPulseAnimY = null
            ctaPulseAnim = null
            activeRenderFn = null
            if (activeDialogRef?.get() === dialog) {
                activeDialogRef = null
            }
            host.onWizardStateSynced()
        }

        dialog.show()
        render()
    }

    private fun buildSteps(activity: ComponentActivity, host: HostCallbacks): List<WizardStep> {
        val ctx = activity.applicationContext
        val wifiOk = Helper.isWifiConnectedNow(ctx)
        val accOk = host.isAccessibilityServiceEnabled()
        val runningOk = HelperTap.available()
        val pairedOk = Helper.paired() || runningOk
        val usbRawOn = Helper.isUsbDebuggingEnabled(ctx)
        val wirelessRawOn = Helper.isWirelessDebuggingEnabled(ctx)
        val devRawOn = Helper.isDeveloperOptionsEnabled(ctx)
        // Once paired/running, Developer Options is intentionally auto-hidden for Ola safety;
        // never re-prompt About Phone or USB/Wireless toggles just because Developer Options was hidden.
        val devOk = devRawOn || pairedOk || runningOk || usbRawOn || wirelessRawOn
        val usbOk = usbRawOn || pairedOk || runningOk
        val wirelessOk = wirelessRawOn || runningOk
        val adbTimeoutOff = Helper.isAdbAuthTimeoutDisabled(ctx)
        val oemAdvice = Helper.oemSecurityAdvice(ctx)
        val oemDone = !oemAdvice.hasToggleSetting || Helper.canWriteSecureSettings(ctx) || runningOk

        val steps = ArrayList<WizardStep>(9)

        steps.add(
            WizardStep(
                id = "wifi",
                title = activity.getString(R.string.wizard_s1_title),
                desc = activity.getString(R.string.wizard_s1_desc),
                ctaLabel = activity.getString(R.string.wizard_s1_btn),
                done = wifiOk,
                doneBadge = activity.getString(R.string.wizard_step_done_connected),
                onAction = { openWifiPanelSafe(activity) }
            )
        )

        val restrictedMissing = Build.VERSION.SDK_INT >= 33 && !accOk
        steps.add(
            WizardStep(
                id = "accessibility",
                title = activity.getString(R.string.wizard_s2_title),
                desc = activity.getString(R.string.wizard_s2_desc),
                ctaLabel = activity.getString(R.string.wizard_s2_btn),
                done = accOk,
                doneBadge = activity.getString(R.string.wizard_step_done_on),
                extraBtnLabel = if (restrictedMissing) activity.getString(R.string.wizard_s2_restricted_btn) else null,
                onExtraClick = if (restrictedMissing) ({ host.openRestrictedSettingsGuide() }) else null,
                onAction = { host.openAccessibilityGuide() }
            )
        )

        steps.add(
            WizardStep(
                id = "dev_options",
                title = activity.getString(R.string.wizard_s3_title),
                desc = activity.getString(R.string.wizard_s3_desc),
                ctaLabel = activity.getString(R.string.wizard_s3_btn),
                done = devOk,
                doneBadge = if (devRawOn) {
                    activity.getString(R.string.wizard_step_done_on)
                } else {
                    activity.getString(R.string.wizard_step_done_hidden_safe)
                },
                onAction = { DevOptionsGuide.openAboutPhone(activity) }
            )
        )

        steps.add(
            WizardStep(
                id = "usb_debug",
                title = activity.getString(R.string.wizard_s4_title),
                desc = activity.getString(R.string.wizard_s4_desc),
                ctaLabel = activity.getString(R.string.wizard_s4_btn),
                done = usbOk,
                doneBadge = activity.getString(R.string.wizard_step_done_on),
                onAction = {
                    host.openDeveloperOptionsGuide(
                        settingKey = "enable_adb",
                        targetLabels = listOf("USB debugging", "यूएसबी डिबगिंग", "USB डीबगिंग")
                    )
                }
            )
        )

        steps.add(
            WizardStep(
                id = "wireless_debug",
                title = activity.getString(R.string.wizard_s5_title),
                desc = activity.getString(R.string.wizard_s5_desc),
                ctaLabel = activity.getString(R.string.wizard_s5_btn),
                done = wirelessOk,
                doneBadge = activity.getString(R.string.wizard_step_done_on),
                onAction = {
                    Helper.requestSettingsAutoScroll(
                        Helper.SettingsScrollTarget.WIRELESS_DEBUGGING,
                        listOf("Wireless debugging", "वायरलेस डिबगिंग", "वायरलेस डीबगिंग")
                    )
                    Helper.openWirelessDebugging(activity)
                }
            )
        )

        val isAwaitingCode = Helper.isAwaitingCodeOrWireless()
        steps.add(
            WizardStep(
                id = "pair_code",
                title = activity.getString(R.string.wizard_s6_title),
                desc = if (isAwaitingCode) {
                    activity.getString(R.string.wizard_s6_pairing)
                } else {
                    activity.getString(R.string.wizard_s6_desc)
                },
                ctaLabel = activity.getString(R.string.wizard_s6_btn),
                done = pairedOk,
                doneBadge = activity.getString(R.string.wizard_step_done_connected),
                onAction = {
                    val missingPerms = StartupPermissions.missingRuntimePermissions(activity)
                    if (missingPerms.isNotEmpty()) {
                        Toast.makeText(
                            activity,
                            "Allow Notifications & Nearby devices so Wireless debugging pairing can work.",
                            Toast.LENGTH_LONG
                        ).show()
                        activity.requestPermissions(missingPerms.toTypedArray(), 40)
                    } else {
                        val err = Helper.beginPairing(activity) { host.onPairingPrompted() }
                        if (err.isNotEmpty()) {
                            Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                        } else {
                            refreshIfShowing()
                        }
                    }
                }
            )
        )

        steps.add(
            WizardStep(
                id = "adb_timeout",
                title = activity.getString(R.string.wizard_s7_title),
                desc = activity.getString(R.string.wizard_s7_desc),
                ctaLabel = if (pairedOk) {
                    activity.getString(R.string.wizard_s7_btn_auto)
                } else {
                    activity.getString(R.string.wizard_s7_btn_manual)
                },
                done = adbTimeoutOff,
                doneBadge = activity.getString(R.string.wizard_step_done_auto),
                extraBtnLabel = if (pairedOk) activity.getString(R.string.wizard_s7_btn_manual) else null,
                onExtraClick = if (pairedOk) ({
                    host.openDeveloperOptionsGuide(
                        settingKey = "adb_authorization_timeout",
                        targetLabels = listOf("Disable ADB authorization timeout", "ADB authorization timeout")
                    )
                }) else null,
                onAction = {
                    Helper.ensureAdbAuthTimeoutDisabledAsync(activity) { ok ->
                        if (ok) {
                            refreshIfShowing()
                        } else {
                            host.openDeveloperOptionsGuide(
                                settingKey = "adb_authorization_timeout",
                                targetLabels = listOf("Disable ADB authorization timeout", "ADB authorization timeout")
                            )
                        }
                    }
                }
            )
        )

        if (oemAdvice.hasToggleSetting) {
            steps.add(
                WizardStep(
                    id = "oem_security",
                    title = activity.getString(R.string.wizard_s8_title),
                    desc = activity.getString(R.string.wizard_s8_desc, oemAdvice.settingName),
                    ctaLabel = activity.getString(R.string.wizard_s8_btn),
                    done = oemDone,
                    doneBadge = activity.getString(R.string.wizard_step_done_on),
                    onAction = {
                        val labels = if (oemAdvice.isXiaomi) {
                            listOf(oemAdvice.settingName, "USB debugging (Security settings)")
                        } else {
                            listOf(oemAdvice.settingName, "Disable permission monitoring")
                        }
                        host.openDeveloperOptionsGuide(oemAdvice.settingKey, labels)
                    }
                )
            )
        }

        steps.add(
            WizardStep(
                id = "start_engine",
                title = activity.getString(R.string.wizard_s9_title),
                desc = activity.getString(R.string.wizard_s9_desc),
                ctaLabel = activity.getString(R.string.wizard_s9_btn),
                done = runningOk,
                doneBadge = activity.getString(R.string.wizard_step_done_on),
                onAction = {
                    Helper.start(activity)
                    refreshIfShowing()
                }
            )
        )

        return steps
    }

    private fun createStepRow(
        activity: ComponentActivity,
        index: Int,
        total: Int,
        step: WizardStep,
        isActive: Boolean,
        isLocked: Boolean,
        activeStepNumber: Int,
        popAnimate: Boolean,
        density: Float
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Left timeline rail: badge + connector line
        val rail = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                (38 * density).toInt(),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val badgeSize = (30 * density).toInt()
        val badgeFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
                topMargin = (2 * density).toInt()
            }
            background = activity.getDrawable(
                when {
                    step.done -> R.drawable.bg_wizard_step_done
                    isActive -> R.drawable.bg_wizard_step_active
                    else -> R.drawable.bg_wizard_step_locked
                }
            )
        }

        val badgeText = TextView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            gravity = Gravity.CENTER
            textSize = if (step.done || isLocked) 13f else 13.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            when {
                step.done -> {
                    text = "✓"
                    setTextColor(Color.WHITE)
                }
                isActive -> {
                    text = "${index + 1}"
                    setTextColor(Color.parseColor("#FACC15"))
                }
                else -> {
                    text = "🔒"
                    setTextColor(Color.parseColor("#94A3B8"))
                }
            }
        }
        badgeFrame.addView(badgeText)
        if (popAnimate && step.done) {
            badgeFrame.scaleX = 0.55f
            badgeFrame.scaleY = 0.55f
            badgeFrame.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(360L)
                .setInterpolator(OvershootInterpolator(2.0f))
                .start()
        }
        rail.addView(badgeFrame)

        if (index < total - 1) {
            val connector = View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (2.5f * density).toInt().coerceAtLeast(3),
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply {
                    topMargin = (4 * density).toInt()
                    bottomMargin = (4 * density).toInt()
                }
                setBackgroundColor(
                    if (step.done) Color.parseColor("#22C55E") else Color.parseColor("#2A3B55")
                )
            }
            rail.addView(connector)
        }
        row.addView(rail)

        // Right step content
        val rightCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginStart = (10 * density).toInt()
                bottomMargin = (14 * density).toInt()
            }
        }

        val titleView = TextView(activity).apply {
            text = step.title
            textSize = if (isActive) 15.5f else 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(
                when {
                    step.done -> Color.parseColor("#86EFAC")
                    isActive -> Color.WHITE
                    else -> Color.parseColor("#8FA3BF")
                }
            )
        }
        rightCol.addView(titleView)

        when {
            step.done -> {
                val sub = TextView(activity).apply {
                    text = step.doneBadge
                    textSize = 12f
                    setTextColor(Color.parseColor("#4ADE80"))
                }
                rightCol.addView(sub)
            }
            isActive -> {
                val doNow = TextView(activity).apply {
                    text = activity.getString(R.string.wizard_do_now)
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#FACC15"))
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(0, (2 * density).toInt(), 0, (6 * density).toInt())
                }
                rightCol.addView(doNow)

                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = activity.getDrawable(R.drawable.bg_wizard_active_card)
                    val p = (13 * density).toInt()
                    setPadding(p, p, p, p)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }

                val descView = TextView(activity).apply {
                    text = step.desc
                    textSize = 13f
                    setLineSpacing(2f * density, 1f)
                    setTextColor(Color.parseColor("#E2E8F0"))
                }
                card.addView(descView)

                val cta = MaterialButton(activity).apply {
                    text = step.ctaLabel
                    isAllCaps = false
                    textSize = 14.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(Color.parseColor("#0B1324"))
                    background = activity.getDrawable(R.drawable.bg_clay_btn_gold)
                    backgroundTintList = null
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (46 * density).toInt()
                    ).apply {
                        topMargin = (12 * density).toInt()
                    }
                    setOnClickListener { step.onAction() }
                }
                ctaPulseAnim = ObjectAnimator.ofFloat(cta, View.ALPHA, 1f, 0.86f, 1f).apply {
                    duration = 1350L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = AccelerateDecelerateInterpolator()
                    start()
                }
                card.addView(cta)

                if (!step.extraBtnLabel.isNullOrBlank() && step.onExtraClick != null) {
                    val extraBtn = MaterialButton(activity).apply {
                        text = step.extraBtnLabel
                        isAllCaps = false
                        textSize = 12.5f
                        setTextColor(Color.parseColor("#BAE6FD"))
                        background = activity.getDrawable(R.drawable.bg_clay_btn_blue)
                        backgroundTintList = null
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (40 * density).toInt()
                        ).apply {
                            topMargin = (8 * density).toInt()
                        }
                        setOnClickListener { step.onExtraClick.invoke() }
                    }
                    card.addView(extraBtn)
                }

                rightCol.addView(card)
            }
            isLocked -> {
                val lockedSub = TextView(activity).apply {
                    text = activity.getString(R.string.wizard_step_locked_fmt, activeStepNumber)
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#64748B"))
                }
                rightCol.addView(lockedSub)
            }
        }

        row.addView(rightCol)
        return row
    }

    private fun openWifiPanelSafe(activity: ComponentActivity) {
        val openedPanel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                activity.startActivity(Intent(Settings.Panel.ACTION_WIFI))
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!openedPanel) {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            }
        }
    }
}
