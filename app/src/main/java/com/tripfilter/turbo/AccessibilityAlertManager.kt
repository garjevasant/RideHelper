package com.vasant.cab

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat

/**
 * Alerts the driver with a high-priority popup & notification whenever any mandatory setting
 * turns off while Ride Helper is enabled, and jumps directly to that setting to activate it.
 */
object AccessibilityAlertManager {
    enum class MandatoryIssue {
        ACCESSIBILITY,
        OVERLAY,
        NOTIFICATION_ACCESS,
        BATTERY,
        POST_NOTIFICATIONS,
        NEARBY_WIFI_DEVICES
    }

    private const val CHANNEL_ID = "helper_alert"
    private const val NOTIF_ID = 17
    private const val SNOOZE_LATER_MS = 15 * 60_000L
    private const val SNOOZE_SETTINGS_MS = 30_000L
    private const val NOTIF_REPEAT_MS = 15 * 60_000L

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var alertView: View? = null
    @Volatile private var shownIssue: MandatoryIssue? = null
    @Volatile private var wm: WindowManager? = null
    @Volatile private var snoozedIssue: MandatoryIssue? = null
    @Volatile private var snoozedUntilMs: Long = 0L
    @Volatile private var lastNotifAtMs: Long = 0L
    @Volatile private var lastNotifIssue: MandatoryIssue? = null

    fun isIssueSnoozed(issue: MandatoryIssue, nowMs: Long = System.currentTimeMillis()): Boolean =
        isAlertSnoozed(issue, snoozedIssue, snoozedUntilMs, nowMs, forceNow = false)

    private const val PREF_TURBO = "turbo_settings"
    private const val KEY_BATTERY_ACK = "battery_oem_acknowledged"
    private const val KEY_BATTERY_PROMPTED = "battery_prompt_opened"

    fun isBatteryAcknowledged(context: Context): Boolean =
        context.getSharedPreferences(PREF_TURBO, Context.MODE_PRIVATE).getBoolean(KEY_BATTERY_ACK, false)

    fun markBatteryAcknowledged(context: Context) {
        context.getSharedPreferences(PREF_TURBO, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BATTERY_ACK, true)
            .remove(KEY_BATTERY_PROMPTED)
            .apply()
    }

    fun markBatteryPromptOpened(context: Context) {
        context.getSharedPreferences(PREF_TURBO, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BATTERY_PROMPTED, true)
            .apply()
    }

    fun consumeBatteryPromptOpened(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREF_TURBO, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_BATTERY_PROMPTED, false)) return false
        prefs.edit().putBoolean(KEY_BATTERY_ACK, true).remove(KEY_BATTERY_PROMPTED).apply()
        return true
    }

    fun isBatteryExemptSatisfied(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val pm = context.getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(context.packageName) == true) {
            if (!isBatteryAcknowledged(context)) markBatteryAcknowledged(context)
            return true
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            if (am?.isBackgroundRestricted == true) return false
        }
        val prefs = context.getSharedPreferences(PREF_TURBO, Context.MODE_PRIVATE)
        if (isBatteryAcknowledged(context)) return true
        return prefs.getBoolean("startup_battery_asked_v1", false) &&
            !prefs.getBoolean(KEY_BATTERY_PROMPTED, false)
    }

    fun firstMissingMandatory(context: Context): MandatoryIssue? {
        if (!isAccessibilityEnabled(context)) return MandatoryIssue.ACCESSIBILITY
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(context)) return MandatoryIssue.OVERLAY
        if (!isNotificationAccessEnabled(context)) return MandatoryIssue.NOTIFICATION_ACCESS
        if (!isBatteryExemptSatisfied(context)) return MandatoryIssue.BATTERY
        if (Build.VERSION.SDK_INT >= 33) {
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return MandatoryIssue.POST_NOTIFICATIONS
            }
            if (context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                return MandatoryIssue.NEARBY_WIFI_DEVICES
            }
        }
        return null
    }

    internal fun isAccessibilityEnabled(context: Context): Boolean {
        val expected = ComponentName(context, com.core.helper.UiAssistService::class.java)
        val legacy = ComponentName(context, TripAccessibilityService::class.java)
        val listed = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').any { raw ->
                    val parsed = ComponentName.unflattenFromString(raw.trim())
                    parsed == expected || parsed == legacy ||
                        raw.trim().equals(expected.flattenToString(), ignoreCase = true)
                }
        }.getOrDefault(false)
        if (listed) return true
        val am = context.getSystemService(AccessibilityManager::class.java)
        val enabled = runCatching {
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        }.getOrNull().orEmpty()
        return enabled.any { info ->
            val id = info.id ?: return@any false
            val parsed = ComponentName.unflattenFromString(id)
            parsed == expected || parsed == legacy ||
                id.equals(expected.flattenToString(), ignoreCase = true)
        }
    }

    internal fun isNotificationAccessEnabled(context: Context): Boolean {
        val expected = ComponentName(context, com.core.helper.NoticeBridgeService::class.java)
        val legacy = ComponentName(context, TripNotificationService::class.java)
        return runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                .orEmpty().split(':').any { raw ->
                    val parsed = ComponentName.unflattenFromString(raw.trim())
                    parsed == expected || parsed == legacy ||
                        raw.trim().equals(expected.flattenToString(), ignoreCase = true)
                }
        }.getOrDefault(false)
    }

    fun issueCopy(localized: Context, issue: MandatoryIssue): Triple<String, String, String> = when (issue) {
        MandatoryIssue.ACCESSIBILITY -> Triple(
            localized.getString(R.string.accessibility_off_alert_title),
            localized.getString(R.string.accessibility_off_alert_message),
            localized.getString(R.string.accessibility_off_alert_action)
        )
        MandatoryIssue.OVERLAY -> Triple(
            "Display Over Other Apps Off!",
            "Overlay permission is turned off. Activate it so Ride Helper stays ready over driver apps.",
            "Activate Overlay"
        )
        MandatoryIssue.NOTIFICATION_ACCESS -> Triple(
            "Notification Access Off!",
            "Notification listener is required to catch ride alerts fast. Activate it now.",
            "Activate Notification Access"
        )
        MandatoryIssue.BATTERY -> Triple(
            "Battery Optimization Exemption Off!",
            "Android still reports battery optimization is on. Your phone's 'Unrestricted' battery setting may be separate; allow Ride Helper to ignore battery optimizations in the Android prompt.",
            "Allow Unrestricted Battery"
        )
        MandatoryIssue.POST_NOTIFICATIONS -> Triple(
            "Notifications Turned Off!",
            "Notifications must be allowed for live status, pairing, and trip alerts.",
            "Allow Notifications"
        )
        MandatoryIssue.NEARBY_WIFI_DEVICES -> Triple(
            "Nearby Devices Permission Off!",
            "Nearby Wi-Fi devices permission is required for Wireless Real-Touch Helper.",
            "Allow Nearby Devices"
        )
    }

    fun showAlert(context: Context, forceNow: Boolean = false, issueOverride: MandatoryIssue? = null) {
        if (!TurboRuntime.enabled || TurboRuntime.pause || TurboRuntime.upiSafetyPaused) return
        val appCtx = context.applicationContext
        if (Helper.isPairingActive() || TripAccessibilityService.isSettingsOrInstallerApp(TripAccessibilityService.currentWindowPkg())) {
            hideOverlayOnly(appCtx)
            return
        }
        val issue = resolveAlertIssue(firstMissingMandatory(appCtx), issueOverride)
        if (issue == null) {
            dismiss(appCtx)
            return
        }
        val localized = LocaleHelper.wrapContext(appCtx)
        val now = System.currentTimeMillis()
        if (isAlertSnoozed(issue, snoozedIssue, snoozedUntilMs, now, forceNow)) {
            return
        }
        if (forceNow) {
            snoozedIssue = null
            snoozedUntilMs = 0L
        }
        if (forceNow || issue != lastNotifIssue || now - lastNotifAtMs >= NOTIF_REPEAT_MS) {
            lastNotifAtMs = now
            lastNotifIssue = issue
            postAlertNotification(appCtx, localized, issue)
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(appCtx)) return
        ui.post {
            if (!TurboRuntime.enabled || TurboRuntime.pause || TurboRuntime.upiSafetyPaused) return@post
            val curNow = System.currentTimeMillis()
            if (isAlertSnoozed(issue, snoozedIssue, snoozedUntilMs, curNow, forceNow)) return@post
            if (alertView != null && shownIssue == issue) return@post
            if (alertView != null) removeOverlayCard()
            showOverlayCard(appCtx, localized, issue)
        }
    }

    fun hideOverlayOnly(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        }
        ui.post { removeOverlayCard() }
    }

    fun dismiss(context: Context) {
        val appCtx = context.applicationContext
        snoozedIssue = null
        snoozedUntilMs = 0L
        lastNotifAtMs = 0L
        lastNotifIssue = null
        runCatching {
            appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        }
        ui.post { removeOverlayCard() }
    }

    fun buildIssueIntent(context: Context, issue: MandatoryIssue): Intent {
        val pkg = context.packageName
        return when (issue) {
            MandatoryIssue.ACCESSIBILITY -> {
                val component = "$pkg/com.core.helper.UiAssistService"
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val bundle = Bundle().apply { putString(":settings:fragment_args_key", component) }
                    putExtra(":settings:fragment_args_key", component)
                    putExtra(":settings:show_fragment_args", bundle)
                }
            }
            MandatoryIssue.OVERLAY -> Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$pkg")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            MandatoryIssue.NOTIFICATION_ACCESS -> {
                val component = ComponentName(context, com.core.helper.NoticeBridgeService::class.java).flattenToString()
                if (Build.VERSION.SDK_INT >= 30) {
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
                    }
                } else {
                    Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        val bundle = Bundle().apply { putString(":settings:fragment_args_key", component) }
                        putExtra(":settings:fragment_args_key", component)
                        putExtra(":settings:show_fragment_args", bundle)
                    }
                }
            }
            MandatoryIssue.BATTERY -> Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$pkg")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            MandatoryIssue.POST_NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 26) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            MandatoryIssue.NEARBY_WIFI_DEVICES -> Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$pkg")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun openIssueSettings(context: Context, issue: MandatoryIssue) {
        if (issue == MandatoryIssue.BATTERY) {
            markBatteryPromptOpened(context)
        }
        val intent = buildIssueIntent(context, issue)
        runCatching { context.startActivity(intent) }
            .onFailure {
                val fallback = when (issue) {
                    MandatoryIssue.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    MandatoryIssue.NOTIFICATION_ACCESS -> Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                    else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(fallback) }
            }
    }

    private fun postAlertNotification(appCtx: Context, localized: Context, issue: MandatoryIssue) {
        val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Mandatory Setup Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
        val (title, message, action) = issueCopy(localized, issue)
        val openPending = PendingIntent.getActivity(
            appCtx,
            17 + issue.ordinal,
            buildIssueIntent(appCtx, issue),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_helper)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .addAction(0, action, openPending)
            .build()
        runCatching { nm.notify(NOTIF_ID, notif) }
    }

    private fun showOverlayCard(appCtx: Context, localized: Context, issue: MandatoryIssue) {
        val manager = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        wm = manager
        val density = appCtx.resources.displayMetrics.density
        fun px(dp: Float): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dp, appCtx.resources.displayMetrics
        ).toInt()

        val (title, message, action) = issueCopy(localized, issue)

        val card = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16f), px(14f), px(16f), px(14f))
            elevation = 16f * density
            background = GradientDrawable().apply {
                cornerRadius = px(18f).toFloat()
                setColor(0xF7260B0B.toInt())
                setStroke(px(2f), 0xFFEF4444.toInt())
            }
        }

        val headerRow = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val badgeSize = px(36f)
        val badge = TextView(appCtx).apply {
            text = "!"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFDC2626.toInt())
            }
        }
        headerRow.addView(badge, LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
            marginEnd = px(12f)
        })

        val textCol = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleView = TextView(appCtx).apply {
            text = title
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
        }
        val msgView = TextView(appCtx).apply {
            text = message
            textSize = 13f
            setTextColor(0xFFFEE2E2.toInt())
            setPadding(0, px(3f), 0, 0)
        }
        textCol.addView(titleView)
        textCol.addView(msgView)
        headerRow.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val closeBtn = TextView(appCtx).apply {
            text = "✕"
            textSize = 15f
            setTextColor(0xFFFCA5A5.toInt())
            setPadding(px(10f), px(4f), px(4f), px(4f))
            setOnClickListener {
                if (issue == MandatoryIssue.BATTERY) markBatteryAcknowledged(appCtx)
                snoozeAndHide(issue, SNOOZE_LATER_MS)
            }
        }
        headerRow.addView(closeBtn)
        card.addView(headerRow)

        val btnRow = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, px(12f), 0, 0)
        }

        val laterBtn = TextView(appCtx).apply {
            text = localized.getString(R.string.accessibility_off_alert_later)
            textSize = 13f
            setTextColor(0xFFFECACA.toInt())
            typeface = Typeface.DEFAULT_BOLD
            setPadding(px(14f), px(9f), px(14f), px(9f))
            setOnClickListener {
                if (issue == MandatoryIssue.BATTERY) markBatteryAcknowledged(appCtx)
                snoozeAndHide(issue, SNOOZE_LATER_MS)
            }
        }
        btnRow.addView(laterBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = px(8f) })

        val actionBtn = TextView(appCtx).apply {
            text = action
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            setPadding(px(16f), px(9f), px(16f), px(9f))
            background = GradientDrawable().apply {
                cornerRadius = px(10f).toFloat()
                setColor(0xFFEF4444.toInt())
            }
            setOnClickListener {
                if (issue == MandatoryIssue.BATTERY) markBatteryAcknowledged(appCtx)
                snoozeAndHide(issue, SNOOZE_SETTINGS_MS)
                openIssueSettings(appCtx, issue)
            }
        }
        btnRow.addView(actionBtn)
        card.addView(btnRow)

        val dm = appCtx.resources.displayMetrics
        val maxWidth = minOf(dm.widthPixels - px(24f), px(420f))
        val overlayType = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            maxWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = px(52f)
        }

        runCatching {
            manager.addView(card, params)
            alertView = card
            shownIssue = issue
            if (!Helper.animDisabledWanted()) {
                card.alpha = 0f
                card.translationY = -px(24f).toFloat()
                card.animate().alpha(1f).translationY(0f).setDuration(220L).start()
            }
        }
    }

    private fun snoozeAndHide(issue: MandatoryIssue, durationMs: Long) {
        snoozedIssue = issue
        snoozedUntilMs = System.currentTimeMillis() + durationMs
        removeOverlayCard()
    }

    private fun removeOverlayCard() {
        val v = alertView ?: return
        alertView = null
        shownIssue = null
        runCatching { wm?.removeViewImmediate(v) }
    }
}

internal fun isAlertSnoozed(
    issue: AccessibilityAlertManager.MandatoryIssue,
    snoozedIssue: AccessibilityAlertManager.MandatoryIssue?,
    snoozedUntilMs: Long,
    nowMs: Long,
    forceNow: Boolean
): Boolean = !forceNow && snoozedIssue == issue && nowMs < snoozedUntilMs

internal fun resolveAlertIssue(
    detectedIssue: AccessibilityAlertManager.MandatoryIssue?,
    issueOverride: AccessibilityAlertManager.MandatoryIssue?
): AccessibilityAlertManager.MandatoryIssue? = detectedIssue ?: issueOverride?.takeIf {
    it == AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY
}
