package com.vasant.cab

import android.app.AlarmManager
import android.app.AppOpsManager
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
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** Keeps background monitoring notification & CPU wake-lock alive without adding a TYPE_APPLICATION_OVERLAY window. */
open class TurboForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastAccountValidationAt = 0L
    private var lastMandatoryPushCheckAt = 0L
    private var lastMandatoryLaunchAt = 0L
    @Volatile private var pausedForUpi = false
    @Volatile private var activeUpiPkg = ""
    @Volatile private var lastUpiSeenAtMs = 0L
    @Volatile private var lastKnownForegroundPkg = ""
    @Volatile private var lastUsageQueryAtMs = 0L
    private var serviceStartedAt = 0L
    private var unboundSinceAt = 0L
    private var helperHealTick = 0
    private val expiryHandler = Handler(Looper.getMainLooper())
    private var upiMonitorThread: HandlerThread? = null
    private var upiHandler: Handler? = null
    private val upiCheckRunnable = object : Runnable {
        override fun run() {
            if (TurboRuntime.enabled || pausedForUpi) {
                if (pausedForUpi || hasUsageStatsPermission(this@TurboForegroundService)) {
                    runCatching { checkForegroundUpiState() }
                }
            }
            if (TurboRuntime.enabled) {
                runCatching { checkAccessibilityWatchdog() }
            } else {
                AccessibilityAlertManager.dismiss(this@TurboForegroundService)
                if (!pausedForUpi) {
                    stopSelf()
                    return
                }
            }
            helperHealTick++
            if (!pausedForUpi && !TurboRuntime.upiSafetyPaused && helperHealTick % 10 == 0 &&
                Helper.paired() && !Helper.stopped() && !HelperTap.available() && Helper.wifi()
            ) {
                runCatching { Helper.kick(this@TurboForegroundService, "lost") }
            }
            val nextDelayMs = if (pausedForUpi) 200L else 1_500L
            upiHandler?.postDelayed(this, nextDelayMs)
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
            if (!AuthSession.isSuperAdmin(this@TurboForegroundService) && !pausedForUpi &&
                SystemClock.elapsedRealtime() - lastMandatoryPushCheckAt >= 45_000L
            ) {
                lastMandatoryPushCheckAt = SystemClock.elapsedRealtime()
                checkMandatoryUpdateInBackground()
            }
            expiryHandler.postDelayed(this, 30_000L)
        }
    }

    private fun checkMandatoryUpdateInBackground() {
        val email = AuthSession.email(this)
        if (email.isBlank() || AuthSession.isSuperAdmin(this)) return
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            Thread({
                val localVer = com.vasant.cab.update.AppUpdater.currentVersionName(this)
                val ann = FirebaseUserRepo.fetchAnnouncement(token).getOrNull()
                val needsGlobal = ann != null && ann.active && ann.mandatoryUpdate &&
                    (ann.minAppVersion.isBlank() || com.vasant.cab.update.AppUpdater.isNewerVersion(ann.minAppVersion, localVer))
                var needsUser = false
                if (!needsGlobal) {
                    val outcome = FirebaseUserRepo.verifyAndBindLogin(
                        token, email, AuthSession.username(this), AuthSession.mobile(this), AuthSession.deviceId(this)
                    )
                    if (outcome is LoginOutcome.Success) {
                        val prevRenewal = AuthSession.renewalAt(this)
                        val hadPro = AuthSession.hasPro(this)
                        val refProfile = ReferralRepo.fetchUserProfile(outcome.user.email).getOrNull()
                        if (refProfile != null) {
                            AuthSession.saveReferralBonusUntil(this, refProfile.welcomeBonusUntil)
                            AuthSession.saveReferralCode(this, refProfile.code)
                        }
                        AuthSession.save(this, outcome.user)
                        TurboRuntime.proUntilAt = AuthSession.renewalAt(this)
                        AppNotifier.notifyPlanActivatedIfNew(this, outcome.user, prevRenewal, hadPro)
                        FirebaseUserRepo.sendAppHeartbeatIfDue(
                            this,
                            token,
                            outcome.user.email,
                            localVer,
                            outcome.user.appVersion
                        )
                        FirebaseUserRepo.syncDriverHealthIfDue(this, outcome.user.email)
                        val forcedVer = outcome.user.forceUpdateVersion.trim()
                        if (forcedVer.isNotBlank() && com.vasant.cab.update.AppUpdater.isNewerVersion(forcedVer, localVer)) {
                            needsUser = true
                        }
                    }
                }
                if ((needsGlobal || needsUser) && !pausedForUpi) {
                    val msg = ann?.message?.takeIf { needsGlobal && it.isNotBlank() }
                        ?: getString(R.string.update_available_msg_fmt, ann?.minAppVersion?.ifBlank { localVer } ?: localVer)
                    AppNotifier.showHeadsUpNotification(
                        this,
                        2003,
                        getString(R.string.dialog_mandatory_update_title),
                        msg,
                        forceMandatoryUpdate = true
                    )
                    val elapsed = SystemClock.elapsedRealtime()
                    val fgPkg = TripAccessibilityService.currentWindowPkg()
                    if (!FloatingOverlayController.isAppVisible() &&
                        !com.vasant.cab.update.AppUpdater.isBusyWithUpdate() &&
                        !TripAccessibilityService.isSettingsOrInstallerApp(fgPkg) &&
                        (Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)) &&
                        elapsed - lastMandatoryLaunchAt >= 60_000L
                    ) {
                        lastMandatoryLaunchAt = elapsed
                        expiryHandler.post {
                            val curFg = TripAccessibilityService.currentWindowPkg()
                            if (!pausedForUpi &&
                                !FloatingOverlayController.isAppVisible() &&
                                !com.vasant.cab.update.AppUpdater.isBusyWithUpdate() &&
                                !TripAccessibilityService.isSettingsOrInstallerApp(curFg)
                            ) {
                                runCatching {
                                    startActivity(
                                        Intent(this@TurboForegroundService, MainActivity::class.java).apply {
                                            addFlags(
                                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                                            )
                                            putExtra("force_mandatory_update", true)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }, "RideHelper-update-push-check").start()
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
                        val prevRenewal = AuthSession.renewalAt(this)
                        val hadPro = AuthSession.hasPro(this)
                        val refProfile = ReferralRepo.fetchUserProfile(outcome.user.email).getOrNull()
                        if (refProfile != null) {
                            AuthSession.saveReferralBonusUntil(this, refProfile.welcomeBonusUntil)
                            AuthSession.saveReferralCode(this, refProfile.code)
                        }
                        AuthSession.save(this, outcome.user)
                        TurboRuntime.proUntilAt = AuthSession.renewalAt(this)
                        AppNotifier.notifyPlanActivatedIfNew(this, outcome.user, prevRenewal, hadPro)
                        val localVer = com.vasant.cab.update.AppUpdater.currentVersionName(this)
                        FirebaseUserRepo.sendAppHeartbeatIfDue(
                            this,
                            token,
                            outcome.user.email,
                            localVer,
                            outcome.user.appVersion
                        )
                        FirebaseUserRepo.syncDriverHealthIfDue(this, outcome.user.email)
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

    private fun ensureForegroundStarted(notif: Notification = notification()): Boolean {
        createChannel()
        val primaryOk = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(7, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(7, notif)
            }
        }.isSuccess
        if (primaryOk) return true
        return runCatching {
            @Suppress("DEPRECATION")
            startForeground(7, notif)
        }.isSuccess
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        serviceStartedAt = System.currentTimeMillis()
        // Satisfy startForegroundService() immediately before any settings/helper disk I/O.
        val fgsOk = ensureForegroundStarted()
        runCatching { TurboRuntime.load(this) }
        TurboRuntime.proUntilAt = if (AuthSession.isSuperAdmin(this)) Long.MAX_VALUE else AuthSession.renewalAt(this)
        if (!fgsOk) {
            TurboRuntime.foregroundRunning = false
            stopSelf()
            return
        }
        TurboRuntime.foregroundRunning = true
        expiryHandler.post(expiryCheck)
        upiMonitorThread = HandlerThread("RH-UpiMonitor", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        upiHandler = Handler(upiMonitorThread!!.looper).also { it.postDelayed(upiCheckRunnable, 1_500L) }
        runCatching { HelperTap.init(this) }
        runCatching { Helper.init(this) }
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
        // Every startForegroundService() delivery must call startForeground() even when stopping right away.
        val startNotif = if (intent?.action == ACTION_UPI_PAUSED) upiPausedNotification() else notification()
        if (!ensureForegroundStarted(startNotif)) {
            TurboRuntime.foregroundRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                pendingUpiPauseUntilMs = 0L
                pausedForUpi = false
                TurboRuntime.enabled = false
                TurboRuntime.save(this)
                AccessibilityAlertManager.dismiss(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPI_PAUSED -> {
                pendingUpiPauseUntilMs = 0L
                pausedForUpi = true
                TurboRuntime.upiSafetyPaused = true
                activeUpiPkg = intent.getStringExtra(EXTRA_UPI_PKG).orEmpty()
                lastUpiSeenAtMs = System.currentTimeMillis()
                lastUsageQueryAtMs = lastUpiSeenAtMs - 1_500L
                if (activeUpiPkg.isNotBlank()) lastKnownForegroundPkg = activeUpiPkg
                val handler = upiHandler ?: expiryHandler
                handler.removeCallbacks(upiCheckRunnable)
                handler.post {
                    setAccessibilityEnabledViaSecure(false)
                    runCatching { getSystemService(NotificationManager::class.java).notify(7, upiPausedNotification()) }
                }
                handler.postDelayed(upiCheckRunnable, 200L)
                return START_STICKY
            }
            ACTION_RESUME_ACCESSIBILITY -> {
                pendingUpiPauseUntilMs = 0L
                pausedForUpi = false
                TurboRuntime.upiSafetyPaused = false
                resumedFromUpiFlag = true
                activeUpiPkg = ""
                val handler = upiHandler ?: expiryHandler
                handler.post {
                    resumeAccessibilityCompat()
                    if (TurboRuntime.enabled) {
                        runCatching { getSystemService(NotificationManager::class.java).notify(7, notification()) }
                    } else {
                        stopSelf()
                    }
                }
                if (!TurboRuntime.enabled) return START_NOT_STICKY
                return START_STICKY
            }
            ACTION_MANUAL_PAUSE_ACCESSIBILITY -> {
                TurboRuntime.pause = true
                TurboRuntime.upiSafetyPaused = true
                TurboRuntime.save(this)
                val handler = upiHandler ?: expiryHandler
                handler.post {
                    if (!setAccessibilityEnabledViaSecure(false)) {
                        TripAccessibilityService.disableNow()
                    }
                    runCatching {
                        getSystemService(NotificationManager::class.java).notify(7, notification())
                    }
                }
                return START_STICKY
            }
            ACTION_MANUAL_RESUME_ACCESSIBILITY -> {
                TurboRuntime.pause = false
                TurboRuntime.upiSafetyPaused = false
                TurboRuntime.enabled = true
                TurboRuntime.save(this)
                val handler = upiHandler ?: expiryHandler
                handler.post { resumeAccessibilityCompat() }
                return START_STICKY
            }
        }
        if (!TurboRuntime.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        refreshEnhanced(this)
        return START_STICKY
    }

    private fun checkForegroundUpiState() {
        val usm = getSystemService(UsageStatsManager::class.java) ?: return
        val now = System.currentTimeMillis()
        val windowStart = if (lastUsageQueryAtMs > 0L) {
            maxOf(lastUsageQueryAtMs - 1_500L, now - 5_000L)
        } else {
            now - 15_000L
        }
        val events = runCatching { usm.queryEvents(windowStart, now) }.getOrNull() ?: return
        lastUsageQueryAtMs = now
        val ev = UsageEvents.Event()
        var latestPkg = lastKnownForegroundPkg
        var latestTs = 0L
        var upiClosedAfterSeen = false
        var newestSensitiveTs = lastUpiSeenAtMs
        var activeSensitive = activeUpiPkg
        @Suppress("DEPRECATION")
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val pkg = ev.packageName.orEmpty()
            if (pkg.isBlank() || pkg == "com.android.systemui") continue
            val isForegroundEv = ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            val isBackgroundEv = ev.eventType == UsageEvents.Event.ACTIVITY_PAUSED ||
                ev.eventType == UsageEvents.Event.ACTIVITY_STOPPED ||
                ev.eventType == UsageEvents.Event.MOVE_TO_BACKGROUND
            val isStoppedEv = ev.eventType == UsageEvents.Event.ACTIVITY_STOPPED
            val step = stepUpiUsageEvent(
                pkg = pkg,
                eventTs = ev.timeStamp,
                isForegroundEv = isForegroundEv,
                isBackgroundEv = isBackgroundEv,
                isStoppedEv = isStoppedEv,
                latestPkg = latestPkg,
                latestTs = latestTs,
                activeUpiPkg = activeSensitive,
                newestSensitiveTs = newestSensitiveTs,
                upiClosedAfterSeen = upiClosedAfterSeen
            )
            latestPkg = step.latestPkg
            latestTs = step.latestTs
            activeSensitive = step.activeUpiPkg
            newestSensitiveTs = step.newestSensitiveTs
            upiClosedAfterSeen = step.upiClosedAfterSeen
        }
        if (latestTs == 0L && !upiClosedAfterSeen) return
        if (latestPkg.isNotBlank()) lastKnownForegroundPkg = latestPkg
        activeUpiPkg = activeSensitive

        val inUpi = !upiClosedAfterSeen && TripAccessibilityService.isSensitivePaymentOrBankingApp(latestPkg)
        if (inUpi && !pausedForUpi) {
            pausedForUpi = true
            TurboRuntime.upiSafetyPaused = true
            activeUpiPkg = latestPkg
            lastUpiSeenAtMs = maxOf(newestSensitiveTs, now)
            TurboRuntime.lastError = "Accessibility paused for UPI safety"
            FloatingOverlayController.pauseForUpi()
            AccessibilityAlertManager.dismiss(this)
            setAccessibilityEnabledViaSecure(false)
            runCatching { getSystemService(NotificationManager::class.java).notify(7, upiPausedNotification()) }
        } else if (!inUpi && pausedForUpi) {
            TurboRuntime.upiSafetyPaused = false
            resumedFromUpiFlag = true
            if (setAccessibilityEnabledViaSecure(true)) {
                pausedForUpi = false
                activeUpiPkg = ""
                TurboRuntime.lastError = ""
                if (TurboRuntime.enabled) {
                    runCatching { getSystemService(NotificationManager::class.java).notify(7, notification()) }
                } else {
                    stopSelf()
                }
            }
        } else if (!inUpi && !pausedForUpi && TurboRuntime.enabled && !isAccessibilityEnabledInSettings()) {
            TurboRuntime.upiSafetyPaused = false
            if (setAccessibilityEnabledViaSecure(true)) {
                if (TurboRuntime.lastError.contains("Accessibility", ignoreCase = true)) {
                    TurboRuntime.lastError = ""
                }
                AccessibilityAlertManager.dismiss(this)
                runCatching { getSystemService(NotificationManager::class.java).notify(7, notification()) }
            }
        }
    }

    private fun checkAccessibilityWatchdog() {
        if (!TurboRuntime.enabled || TurboRuntime.pause || pausedForUpi ||
            TripAccessibilityService.isSensitivePaymentOrBankingApp(lastKnownForegroundPkg)
        ) {
            unboundSinceAt = 0L
            AccessibilityAlertManager.dismiss(this)
            return
        }
        if (Helper.isPairingActive() || TripAccessibilityService.isSettingsOrInstallerApp(lastKnownForegroundPkg)) {
            unboundSinceAt = 0L
            AccessibilityAlertManager.hideOverlayOnly(this)
            return
        }
        val missing = AccessibilityAlertManager.firstMissingMandatory(this)
        if (missing == AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY && setAccessibilityEnabledViaSecure(true)) {
            unboundSinceAt = 0L
            if (TurboRuntime.lastError.contains("Accessibility", ignoreCase = true)) {
                TurboRuntime.lastError = ""
            }
            val nextMissing = AccessibilityAlertManager.firstMissingMandatory(this)
            if (nextMissing == null) {
                AccessibilityAlertManager.dismiss(this)
                getSystemService(NotificationManager::class.java).notify(7, notification())
                return
            }
            AccessibilityAlertManager.showAlert(this, issueOverride = nextMissing)
            return
        }
        if (missing != null) {
            unboundSinceAt = 0L
            val (title, _, _) = AccessibilityAlertManager.issueCopy(this, missing)
            TurboRuntime.lastError = title
            AccessibilityAlertManager.showAlert(this, issueOverride = missing)
        } else {
            val now = System.currentTimeMillis()
            val bound = TripAccessibilityService.isRunning()
            if (bound) {
                unboundSinceAt = 0L
                AccessibilityAlertManager.dismiss(this)
                return
            }
            if (unboundSinceAt == 0L) unboundSinceAt = now
            if (shouldReportUnboundAccessibility(bound = false, unboundElapsedMs = now - unboundSinceAt, serviceUptimeMs = now - serviceStartedAt)) {
                TurboRuntime.lastError = "Accessibility service is off"
                AccessibilityAlertManager.showAlert(this, issueOverride = AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY)
            }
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
            if (updated != existing) {
                android.provider.Settings.Secure.putString(
                    cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated
                )
            }
            // Only assert ACCESSIBILITY_ENABLED = 1 on resume; avoid toggling global accessibility off to 0 (prevents OS stutter during UPI open).
            if (enable) {
                android.provider.Settings.Secure.putInt(
                    cr, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1
                )
            }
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
        .setSmallIcon(R.drawable.ic_stat_helper)
        .setContentTitle("RideHelper")
        .setContentText("Background service is active")
        .setSilent(true)
        .setOnlyAlertOnce(true)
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
            .setSmallIcon(R.drawable.ic_stat_helper)
            .setContentTitle("RideHelper paused for UPI")
            .setContentText("Accessibility paused safely. Auto-resumes when UPI app closes.")
            .setSilent(true)
            .setOnlyAlertOnce(true)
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
        upiHandler?.removeCallbacks(upiCheckRunnable)
        upiHandler = null
        runCatching { upiMonitorThread?.quitSafely() }
        upiMonitorThread = null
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
        const val ACTION_MANUAL_PAUSE_ACCESSIBILITY = "com.tripfilter.turbo.MANUAL_PAUSE_ACCESSIBILITY"
        const val ACTION_MANUAL_RESUME_ACCESSIBILITY = "com.tripfilter.turbo.MANUAL_RESUME_ACCESSIBILITY"
        const val EXTRA_UPI_PKG = "upi_pkg"
        internal const val UNBOUND_REBIND_GRACE_MS = 6_000L
        @Volatile private var instance: TurboForegroundService? = null
        @Volatile private var pendingUpiPauseUntilMs = 0L
        @Volatile private var resumedFromUpiFlag = false

        fun requestManualAccessibilityPause(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, com.core.helper.BackgroundKeepService::class.java)
                        .setAction(ACTION_MANUAL_PAUSE_ACCESSIBILITY)
                )
            }
        }

        fun requestManualAccessibilityResume(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, com.core.helper.BackgroundKeepService::class.java)
                        .setAction(ACTION_MANUAL_RESUME_ACCESSIBILITY)
                )
            }
        }

        internal data class UpiUsageStep(
            val latestPkg: String,
            val latestTs: Long,
            val activeUpiPkg: String,
            val newestSensitiveTs: Long,
            val upiClosedAfterSeen: Boolean
        )

        internal fun stepUpiUsageEvent(
            pkg: String,
            eventTs: Long,
            isForegroundEv: Boolean,
            isBackgroundEv: Boolean,
            isStoppedEv: Boolean,
            latestPkg: String,
            latestTs: Long,
            activeUpiPkg: String,
            newestSensitiveTs: Long,
            upiClosedAfterSeen: Boolean
        ): UpiUsageStep {
            if (isForegroundEv && eventTs >= latestTs) {
                return if (TripAccessibilityService.isSensitivePaymentOrBankingApp(pkg)) {
                    UpiUsageStep(
                        latestPkg = pkg,
                        latestTs = eventTs,
                        activeUpiPkg = pkg,
                        newestSensitiveTs = maxOf(newestSensitiveTs, eventTs),
                        upiClosedAfterSeen = false
                    )
                } else {
                    UpiUsageStep(
                        latestPkg = pkg,
                        latestTs = eventTs,
                        activeUpiPkg = activeUpiPkg,
                        newestSensitiveTs = newestSensitiveTs,
                        upiClosedAfterSeen = true
                    )
                }
            }
            if (isBackgroundEv &&
                (pkg == activeUpiPkg || TripAccessibilityService.isSensitivePaymentOrBankingApp(pkg)) &&
                eventTs >= newestSensitiveTs &&
                (isStoppedEv || eventTs - newestSensitiveTs >= 250L)
            ) {
                return UpiUsageStep(
                    latestPkg = latestPkg,
                    latestTs = latestTs,
                    activeUpiPkg = activeUpiPkg,
                    newestSensitiveTs = newestSensitiveTs,
                    upiClosedAfterSeen = true
                )
            }
            return UpiUsageStep(latestPkg, latestTs, activeUpiPkg, newestSensitiveTs, upiClosedAfterSeen)
        }

        fun consumeResumedFromUpi(): Boolean {
            val v = resumedFromUpiFlag
            resumedFromUpiFlag = false
            return v
        }

        @Suppress("DEPRECATION")
        fun hasUsageStatsPermission(context: Context): Boolean {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val uid = android.os.Process.myUid()
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, context.packageName)
            } else {
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, context.packageName)
            }
            return mode == AppOpsManager.MODE_ALLOWED
        }

        fun isPausedForUpi(): Boolean = instance?.pausedForUpi == true || System.currentTimeMillis() < pendingUpiPauseUntilMs

        /** Prevents false "Accessibility off" flashes during brief OS rebinds while Settings still keeps the service enabled. */
        internal fun shouldReportUnboundAccessibility(
            bound: Boolean,
            unboundElapsedMs: Long,
            serviceUptimeMs: Long,
            graceMs: Long = UNBOUND_REBIND_GRACE_MS
        ): Boolean = !bound && serviceUptimeMs > 4_000L && unboundElapsedMs >= graceMs

        fun notifyUpiPaused(context: Context, upiPkg: String = ""): Boolean {
            // Set before disableSelf() triggers onUnbind/onDestroy ahead of startForegroundService().
            pendingUpiPauseUntilMs = System.currentTimeMillis() + 5_000L
            instance?.let { svc ->
                svc.pausedForUpi = true
                svc.unboundSinceAt = 0L
                if (upiPkg.isNotBlank()) svc.activeUpiPkg = upiPkg
                svc.lastUpiSeenAtMs = System.currentTimeMillis()
            }
            return runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, com.core.helper.BackgroundKeepService::class.java)
                        .setAction(ACTION_UPI_PAUSED)
                        .putExtra(EXTRA_UPI_PKG, upiPkg)
                )
                true
            }.getOrDefault(false)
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
