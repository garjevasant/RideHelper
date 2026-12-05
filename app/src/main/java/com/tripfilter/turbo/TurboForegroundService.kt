package com.vasant.cab

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** Keeps background monitoring notification & CPU wake-lock alive without adding a TYPE_APPLICATION_OVERLAY window. */
open class TurboForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastAccountValidationAt = 0L
    @Volatile private var pausedForUpi = false
    @Volatile private var lastKnownForegroundPkg = ""
    private var serviceStartedAt = 0L
    private var helperHealTick = 0
    private val expiryHandler = Handler(Looper.getMainLooper())
    private val upiCheckRunnable = object : Runnable {
        override fun run() {
            if (TurboRuntime.enabled) {
                runCatching { checkForegroundUpiState() }
                runCatching { checkAccessibilityWatchdog() }
            } else {
                AccessibilityAlertManager.dismiss(this@TurboForegroundService)
            }
            helperHealTick++
            if (helperHealTick % 10 == 0 && Helper.paired() && !Helper.stopped() && !HelperTap.available() && Helper.wifi()) {
                runCatching { Helper.kick(this@TurboForegroundService, "lost") }
            }
            expiryHandler.postDelayed(this, 1_500L)
        }
    }
    private val expiryCheck = object : Runnable {
        override fun run() {
            val expiry = TurboRuntime.proUntilAt
            val now = TrustedClock.nowMs(this@TurboForegroundService)
            if (!AuthSession.isSuperAdmin(this@TurboForegroundService) && expiry <= now) {
                TurboRuntime.enabled = false
                TurboRuntime.save(this@TurboForegroundService)
                stopSelf()
                return
            }
            if (!AuthSession.isSuperAdmin(this@TurboForegroundService) && now - lastAccountValidationAt >= 1_800_000L) {
                lastAccountValidationAt = now
                validateAccountInBackground()
            }
            expiryHandler.postDelayed(this, 30_000L)
        }
    }

    private fun validateAccountInBackground() {
        val email = AuthSession.email(this)
        if (email.isBlank()) return
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            Thread({
                val outcome = FirebaseUserRepo.verifyAndBindLogin(
                    token, email, AuthSession.username(this), AuthSession.mobile(this), AuthSession.deviceId(this)
                )
                when (outcome) {
                    is LoginOutcome.Success -> {
                        AuthSession.save(this, outcome.user)
                        TurboRuntime.proUntilAt = outcome.user.renewalAt
                        if (!AuthSession.hasPro(this)) revokeAccount()
                    }
                    is LoginOutcome.Unregistered, is LoginOutcome.NeedsRegistration,
                    is LoginOutcome.DeviceLocked, is LoginOutcome.MobileMismatch -> revokeAccount()
                    else -> Unit // Preserve cached access during temporary network/auth outages.
                }
            }, "RideHelper-account-check").start()
        }
    }

    private fun revokeAccount() {
        TurboRuntime.enabled = false
        TurboRuntime.save(this)
        sendBroadcast(Intent(MainActivity.ACTION_ACCOUNT_REVOKED).setPackage(packageName))
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        serviceStartedAt = System.currentTimeMillis()
        runCatching { TurboRuntime.load(this) }
        TurboRuntime.proUntilAt = if (AuthSession.isSuperAdmin(this)) Long.MAX_VALUE else AuthSession.renewalAt(this)
        expiryHandler.post(expiryCheck)
        expiryHandler.postDelayed(upiCheckRunnable, 1_500L)
        runCatching { HelperTap.init(this) }
        runCatching { Helper.init(this) }
        TurboRuntime.foregroundRunning = true
        createChannel()
        val fgsOk = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(7, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(7, notification())
            }
        }.isSuccess
        if (!fgsOk) {
            TurboRuntime.foregroundRunning = false
            stopSelf()
            return
        }
        runCatching {
            if (getSharedPreferences("turbo_settings", MODE_PRIVATE).getBoolean("wake_lock", true)) {
                wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideHelper:KeepAlive")
                    .apply { acquire() }
            }
        }
        TripAccessibilityService.refreshPill(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                TurboRuntime.enabled = false
                TurboRuntime.save(this)
                AccessibilityAlertManager.dismiss(this)
                runCatching {
                    createChannel()
                    if (Build.VERSION.SDK_INT >= 34) {
                        startForeground(7, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    } else {
                        startForeground(7, notification())
                    }
                }
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPI_PAUSED -> {
                pausedForUpi = true
                setAccessibilityEnabledViaSecure(false)
                getSystemService(NotificationManager::class.java).notify(7, upiPausedNotification())
                return START_STICKY
            }
            ACTION_RESUME_ACCESSIBILITY -> {
                pausedForUpi = false
                resumeAccessibilityCompat()
                getSystemService(NotificationManager::class.java).notify(7, notification())
                return START_STICKY
            }
        }
        refreshEnhanced(this)
        return START_STICKY
    }

    private fun checkForegroundUpiState() {
        val usm = getSystemService(UsageStatsManager::class.java) ?: return
        val now = System.currentTimeMillis()
        val events = runCatching { usm.queryEvents(now - 10_000L, now) }.getOrNull() ?: return
        val ev = UsageEvents.Event()
        var latestPkg = lastKnownForegroundPkg
        var latestTs = 0L
        @Suppress("DEPRECATION")
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val isForegroundEv = ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            if (isForegroundEv && ev.timeStamp >= latestTs) {
                val pkg = ev.packageName.orEmpty()
                if (pkg.isNotBlank() && pkg != "com.android.systemui") {
                    latestTs = ev.timeStamp
                    latestPkg = pkg
                }
            }
        }
        if (latestPkg.isBlank()) return
        lastKnownForegroundPkg = latestPkg

        val inUpi = TripAccessibilityService.isSensitivePaymentOrBankingApp(latestPkg)
        if (inUpi && !pausedForUpi) {
            pausedForUpi = true
            TurboRuntime.lastError = "Accessibility paused for UPI safety"
            setAccessibilityEnabledViaSecure(false)
            getSystemService(NotificationManager::class.java).notify(7, upiPausedNotification())
        } else if (!inUpi && pausedForUpi) {
            if (setAccessibilityEnabledViaSecure(true)) {
                pausedForUpi = false
                TurboRuntime.lastError = ""
                getSystemService(NotificationManager::class.java).notify(7, notification())
            }
        } else if (!inUpi && !pausedForUpi && TurboRuntime.enabled && !isAccessibilityEnabledInSettings()) {
            if (setAccessibilityEnabledViaSecure(true)) {
                if (TurboRuntime.lastError.contains("Accessibility", ignoreCase = true)) {
                    TurboRuntime.lastError = ""
                }
                AccessibilityAlertManager.dismiss(this)
                getSystemService(NotificationManager::class.java).notify(7, notification())
            }
        }
    }

    private fun checkAccessibilityWatchdog() {
        if (!TurboRuntime.enabled || pausedForUpi || TripAccessibilityService.isSensitivePaymentOrBankingApp(lastKnownForegroundPkg)) {
            AccessibilityAlertManager.dismiss(this)
            return
        }
        val enabledInSettings = isAccessibilityEnabledInSettings()
        val bound = TripAccessibilityService.isRunning()
        if (!enabledInSettings || (!bound && System.currentTimeMillis() - serviceStartedAt > 4_000L)) {
            if (!enabledInSettings && setAccessibilityEnabledViaSecure(true)) {
                if (TurboRuntime.lastError.contains("Accessibility", ignoreCase = true)) {
                    TurboRuntime.lastError = ""
                }
                AccessibilityAlertManager.dismiss(this)
                getSystemService(NotificationManager::class.java).notify(7, notification())
                return
            }
            if (!isAccessibilityEnabledInSettings()) {
                TurboRuntime.lastError = "Accessibility service is off"
                AccessibilityAlertManager.showAlert(this)
            }
        } else {
            AccessibilityAlertManager.dismiss(this)
        }
    }

    private fun isAccessibilityEnabledInSettings(): Boolean {
        val component = "${packageName}/com.core.helper.UiAssistService"
        val existing = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return existing.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun setAccessibilityEnabledViaSecure(enable: Boolean): Boolean {
        val hasSecure = checkCallingOrSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasSecure) return false
        val component = "${packageName}/com.core.helper.UiAssistService"
        return runCatching {
            val cr = contentResolver
            val existing = android.provider.Settings.Secure.getString(
                cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val parts = existing.split(':').filter { it.isNotBlank() }
            val updated = if (enable) {
                if (parts.any { it.equals(component, ignoreCase = true) }) existing
                else (parts + component).joinToString(":")
            } else {
                parts.filterNot { it.equals(component, ignoreCase = true) }.joinToString(":")
            }
            android.provider.Settings.Secure.putString(
                cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated
            )
            android.provider.Settings.Secure.putInt(
                cr, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                if (updated.isNotBlank()) 1 else 0
            )
            true
        }.getOrDefault(false)
    }

    private fun resumeAccessibilityCompat() {
        if (setAccessibilityEnabledViaSecure(true)) {
            TurboRuntime.lastError = ""
            return
        }
        runCatching {
            startActivity(
                Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (TurboRuntime.enabled) {
            runCatching {
                ContextCompat.startForegroundService(this, Intent(this, com.core.helper.BackgroundKeepService::class.java))
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun notification(): Notification = NotificationCompat.Builder(this, "helper_bg")
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setContentTitle("RideHelper")
        .setContentText("Background service is active")
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    private fun upiPausedNotification(): Notification {
        val resumePending = PendingIntent.getService(
            this,
            9,
            Intent(this, com.core.helper.BackgroundKeepService::class.java).setAction(ACTION_RESUME_ACCESSIBILITY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, "helper_bg")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("RideHelper paused for UPI")
            .setContentText("Accessibility turned off for safe payment. Tap Resume after paying.")
            .setOngoing(true)
            .addAction(0, "Resume Helper", resumePending)
            .setContentIntent(resumePending)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("helper_bg", "Background service", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        expiryHandler.removeCallbacks(expiryCheck)
        expiryHandler.removeCallbacks(upiCheckRunnable)
        if (instance === this) instance = null
        val recover = TurboRuntime.enabled
        TurboRuntime.foregroundRunning = false
        if (recover) {
            TurboRuntime.lastError = "Foreground service stopped; recovery scheduled"
            TurboRuntime.save(this)
            val restart = PendingIntent.getBroadcast(
                this,
                42,
                Intent(this, com.core.helper.StateRecoverReceiver::class.java).setAction(TurboBootReceiver.ACTION_RECOVER),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching {
                (getSystemService(ALARM_SERVICE) as AlarmManager).set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 1_000L,
                    restart
                )
            }
        }
        runCatching { wakeLock?.release() }
        TripAccessibilityService.refreshPill(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STOP = "com.tripfilter.turbo.STOP"
        const val ACTION_UPI_PAUSED = "com.tripfilter.turbo.UPI_PAUSED"
        const val ACTION_RESUME_ACCESSIBILITY = "com.tripfilter.turbo.RESUME_ACCESSIBILITY"
        @Volatile private var instance: TurboForegroundService? = null

        fun isPausedForUpi(): Boolean = instance?.pausedForUpi == true

        fun notifyUpiPaused(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, com.core.helper.BackgroundKeepService::class.java).setAction(ACTION_UPI_PAUSED)
                )
            }
        }

        fun clearForTap(x: Int, y: Int) {
            TripAccessibilityService.clearOverlayForTap(x, y)
        }

        fun refresh(context: Context) {
            refreshEnhanced(context)
        }

        fun refreshEnhanced(context: Context) {
            TripAccessibilityService.refreshPill(context)
        }
    }
}
