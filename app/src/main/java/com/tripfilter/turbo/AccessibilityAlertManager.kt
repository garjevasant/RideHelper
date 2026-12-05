package com.vasant.cab

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat

/**
 * Alerts the driver in their selected language (English, Hindi, or Marathi) whenever
 * Accessibility turns off while Ride Helper is enabled.
 */
object AccessibilityAlertManager {
    private const val CHANNEL_ID = "helper_alert"
    private const val NOTIF_ID = 17
    private const val SNOOZE_LATER_MS = 60_000L
    private const val SNOOZE_SETTINGS_MS = 15_000L

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var alertView: View? = null
    @Volatile private var wm: WindowManager? = null
    @Volatile private var snoozedUntilMs: Long = 0L
    @Volatile private var lastNotifAtMs: Long = 0L

    fun showAlert(context: Context, forceNow: Boolean = false) {
        if (!TurboRuntime.enabled) return
        val appCtx = context.applicationContext
        val localized = LocaleHelper.wrapContext(appCtx)
        val now = System.currentTimeMillis()
        if (!forceNow && now - lastNotifAtMs >= 15_000L || forceNow) {
            lastNotifAtMs = now
            postAlertNotification(appCtx, localized)
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(appCtx)) return
        ui.post {
            if (!TurboRuntime.enabled) return@post
            val curNow = System.currentTimeMillis()
            if (!forceNow && curNow < snoozedUntilMs) return@post
            if (alertView != null) return@post
            showOverlayCard(appCtx, localized)
        }
    }

    fun dismiss(context: Context) {
        val appCtx = context.applicationContext
        snoozedUntilMs = 0L
        lastNotifAtMs = 0L
        runCatching {
            appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        }
        ui.post { removeOverlayCard() }
    }

    private fun buildAccessibilityIntent(context: Context): Intent {
        val component = "${context.packageName}/com.core.helper.UiAssistService"
        return Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val bundle = Bundle().apply { putString(":settings:fragment_args_key", component) }
            putExtra(":settings:fragment_args_key", component)
            putExtra(":settings:show_fragment_args", bundle)
        }
    }

    private fun openAccessibilitySettings(context: Context) {
        val intent = buildAccessibilityIntent(context)
        runCatching { context.startActivity(intent) }
            .onFailure {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
    }

    private fun postAlertNotification(appCtx: Context, localized: Context) {
        val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    localized.getString(R.string.accessibility_off_alert_title),
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
        val openPending = PendingIntent.getActivity(
            appCtx,
            17,
            buildAccessibilityIntent(appCtx),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(localized.getString(R.string.accessibility_off_alert_title))
            .setContentText(localized.getString(R.string.accessibility_off_alert_message))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(localized.getString(R.string.accessibility_off_alert_message))
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .addAction(0, localized.getString(R.string.accessibility_off_alert_action), openPending)
            .build()
        runCatching { nm.notify(NOTIF_ID, notif) }
    }

    private fun showOverlayCard(appCtx: Context, localized: Context) {
        val manager = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        wm = manager
        val density = appCtx.resources.displayMetrics.density
        fun px(dp: Float): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dp, appCtx.resources.displayMetrics
        ).toInt()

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
            text = localized.getString(R.string.accessibility_off_alert_title)
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
        }
        val msgView = TextView(appCtx).apply {
            text = localized.getString(R.string.accessibility_off_alert_message)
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
                snoozedUntilMs = System.currentTimeMillis() + SNOOZE_LATER_MS
                removeOverlayCard()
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
                snoozedUntilMs = System.currentTimeMillis() + SNOOZE_LATER_MS
                removeOverlayCard()
            }
        }
        btnRow.addView(laterBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = px(8f) })

        val actionBtn = TextView(appCtx).apply {
            text = localized.getString(R.string.accessibility_off_alert_action)
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            setPadding(px(16f), px(9f), px(16f), px(9f))
            background = GradientDrawable().apply {
                cornerRadius = px(10f).toFloat()
                setColor(0xFFEF4444.toInt())
            }
            setOnClickListener {
                snoozedUntilMs = System.currentTimeMillis() + SNOOZE_SETTINGS_MS
                removeOverlayCard()
                openAccessibilitySettings(appCtx)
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
            card.alpha = 0f
            card.translationY = -px(24f).toFloat()
            card.animate().alpha(1f).translationY(0f).setDuration(220L).start()
        }
    }

    private fun removeOverlayCard() {
        val v = alertView ?: return
        alertView = null
        runCatching { wm?.removeViewImmediate(v) }
    }
}
