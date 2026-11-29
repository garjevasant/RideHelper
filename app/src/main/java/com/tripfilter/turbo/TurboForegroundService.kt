package com.vasant.cab

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryCheck = object : Runnable {
        override fun run() {
            val expiry = TurboRuntime.proUntilAt
            val now = System.currentTimeMillis()
            if (!AuthSession.isSuperAdmin(this@TurboForegroundService) && expiry <= now) {
                TurboRuntime.enabled = false
                TurboRuntime.save(this@TurboForegroundService)
                stopSelf()
                return
            }
            if (!AuthSession.isSuperAdmin(this@TurboForegroundService) && now - lastAccountValidationAt >= 120_000L) {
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
                    is LoginOutcome.Unregistered, is LoginOutcome.DeviceLocked, is LoginOutcome.MobileMismatch -> revokeAccount()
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
        runCatching { TurboRuntime.load(this) }
        TurboRuntime.proUntilAt = if (AuthSession.isSuperAdmin(this)) Long.MAX_VALUE else AuthSession.renewalAt(this)
        expiryHandler.post(expiryCheck)
        runCatching { HelperTap.init(this) }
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
        if (intent?.action == ACTION_STOP) {
            TurboRuntime.enabled = false
            TurboRuntime.save(this)
            stopSelf()
            return START_NOT_STICKY
        }
        refreshEnhanced(this)
        return START_STICKY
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

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("helper_bg", "Background service", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        expiryHandler.removeCallbacks(expiryCheck)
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
        @Volatile private var instance: TurboForegroundService? = null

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
