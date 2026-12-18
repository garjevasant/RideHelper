package com.vasant.cab

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * Persistent background Foreground Service for logged-in SuperAdmin:
 * - Keeps PhonePe SoundBox TTS warmed up and active even when Admin UI is closed or minimised.
 * - Immediately checks pending recharge requests whenever a PhonePe credit arrives (and polls
 *   every 25s in background) so matched recharge plans surface a 1-tap Activate notification
 *   with zero cold-start delay.
 */
class AdminSoundBoxService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val activeNotifIds = HashSet<Int>()

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isEligibleAdmin(this@AdminSoundBoxService)) {
                stopSelf()
                return
            }
            AdminSoundBox.warmUp(this@AdminSoundBoxService)
            VoiceAnnouncer.get(this@AdminSoundBoxService)
            checkPendingRechargesAsync(reasonCredit = null)
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val fgsOk = ensureForegroundStarted(buildForegroundNotification())
        if (!fgsOk) {
            stopSelf()
            return
        }
        AdminSoundBox.warmUp(this)
        VoiceAnnouncer.get(this)
        mainHandler.post(pollRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ensureForegroundStarted(buildForegroundNotification())) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!isEligibleAdmin(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                clearAllRechargeNotifications()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CHECK_RECHARGE_NOW -> {
                AdminSoundBox.warmUp(this)
                refreshForegroundNotification()
                val amount = intent.getIntExtra(EXTRA_CREDIT_AMOUNT, 0)
                val payer = intent.getStringExtra(EXTRA_CREDIT_PAYER).orEmpty()
                val creditHint = if (amount > 0) amount to payer else null
                checkPendingRechargesAsync(creditHint)
            }
            else -> {
                refreshForegroundNotification()
                checkPendingRechargesAsync(null)
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (isEligibleAdmin(this)) {
            runCatching {
                ContextCompat.startForegroundService(this, Intent(this, AdminSoundBoxService::class.java))
            }
            scheduleRecoveryAlarm(this)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pollRunnable)
        io.shutdownNow()
        if (instance === this) instance = null
        if (isEligibleAdmin(this)) {
            scheduleRecoveryAlarm(this)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureForegroundStarted(notif: Notification): Boolean {
        ensureChannels()
        val primaryOk = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_FG_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_FG_ID, notif)
            }
        }.isSuccess
        if (primaryOk) return true
        return runCatching {
            @Suppress("DEPRECATION")
            startForeground(NOTIF_FG_ID, notif)
        }.isSuccess
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_FG, "Admin PhonePe SoundBox", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Keeps PhonePe SoundBox & instant recharge verification active in background"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RECHARGE, "Admin Recharge Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Instant 1-tap activation alerts when drivers send recharge payments"
                enableVibration(true)
            }
        )
    }

    private fun refreshForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIF_FG_ID, buildForegroundNotification()) }
    }

    private fun buildForegroundNotification(): Notification {
        val latest = PaytmPaymentStore.listRecent(this).firstOrNull()
        val soundOn = AdminSoundBox.isEnabled(this)
        val openPi = PendingIntent.getActivity(
            this,
            901,
            Intent(this, SuperAdminActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val checkPi = PendingIntent.getService(
            this,
            902,
            Intent(this, AdminSoundBoxService::class.java).setAction(ACTION_CHECK_RECHARGE_NOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (soundOn) "🔊 PhonePe SoundBox Active" else "🔇 PhonePe Monitor Active"
        val text = if (latest != null) {
            val who = latest.payerName.ifBlank { latest.appLabel() }
            "Last: ₹${latest.amountRs} from $who · Tap to open Admin"
        } else {
            "Listening PhonePe & recharge requests in background"
        }
        return NotificationCompat.Builder(this, CHANNEL_FG)
            .setSmallIcon(R.drawable.ic_stat_helper)
            .setContentTitle(title)
            .setContentText(text)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "Check Recharges", checkPi)
            .build()
    }

    private fun checkPendingRechargesAsync(reasonCredit: Pair<Int, String>?) {
        if (!isEligibleAdmin(this)) return
        val adminEmail = AuthSession.email(this)
        if (adminEmail.isBlank()) return
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank() || io.isShutdown) return@freshIdToken
            runCatching {
                io.execute {
                    val res = FirebaseUserRepo.listPendingRechargeRequests(token, adminEmail)
                    val pending = res.getOrNull() ?: return@execute
                    if (pending.isEmpty()) {
                        clearAllRechargeNotifications()
                        return@execute
                    }
                    val activeIds = HashSet<Int>()
                    pending.take(5).forEach { req ->
                        val notifId = notifIdForRequest(req.id)
                        activeIds.add(notifId)
                        val match = PaytmPaymentStore.findMatchForRequest(this, req.priceRs, req.requestedAt)
                        val reqKey = "${req.id}@${req.requestedAt}"
                        val shouldAlertBg = !isAdminUiVisible &&
                            (markAlertedIfNew(this, reqKey) || (reasonCredit != null && reasonCredit.first == req.priceRs))

                        if (!isAdminUiVisible || match != null) {
                            postRechargeActionNotification(req, match, notifId)
                        }
                        if (shouldAlertBg) {
                            triggerBackgroundRechargeVoice(req, match)
                        }
                    }
                    val nm = getSystemService(NotificationManager::class.java)
                    synchronized(activeNotifIds) {
                        val stale = activeNotifIds.filter { it !in activeIds }
                        stale.forEach { id -> nm?.cancel(id) }
                        activeNotifIds.clear()
                        activeNotifIds.addAll(activeIds)
                    }
                }
            }
        }
    }

    private fun postRechargeActionNotification(
        req: FirebaseUserRepo.RechargeRequest,
        matchedCredit: PaytmCreditEvent?,
        notifId: Int
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val driverLabel = req.username.ifBlank { req.email }
        val planLabel = req.planLabel.ifBlank { "${req.planDays} Days" }
        val title = if (matchedCredit != null) {
            val who = matchedCredit.payerName.ifBlank { matchedCredit.appLabel() }
            "⚡ PhonePe ₹${req.priceRs} Matched · $driverLabel ($who)"
        } else {
            "🔔 Recharge ₹${req.priceRs} · $driverLabel"
        }
        val body = buildString {
            append("$planLabel Plan")
            if (req.mobile.isNotBlank()) append(" · ${req.mobile}")
            if (matchedCredit != null) {
                append(" · PhonePe verified — tap Activate for instant Pro")
            } else {
                append(" · Tap to verify & activate")
            }
        }

        val openIntent = Intent(this, SuperAdminActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPi = PendingIntent.getActivity(
            this,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val activateIntent = Intent(this, AdminPlanActionReceiver::class.java).apply {
            action = AdminPlanActionReceiver.ACTION_ACTIVATE_RECHARGE
            putExtra(AdminPlanActionReceiver.EXTRA_NOTIF_ID, notifId)
            putExtra(AdminPlanActionReceiver.EXTRA_REQ_ID, req.id)
            putExtra(AdminPlanActionReceiver.EXTRA_EMAIL, req.email)
            putExtra(AdminPlanActionReceiver.EXTRA_USERNAME, req.username)
            putExtra(AdminPlanActionReceiver.EXTRA_PLAN_DAYS, req.planDays)
            putExtra(AdminPlanActionReceiver.EXTRA_PLAN_LABEL, planLabel)
            putExtra(AdminPlanActionReceiver.EXTRA_PRICE_RS, req.priceRs)
            putExtra(AdminPlanActionReceiver.EXTRA_CREDIT_ID, matchedCredit?.id.orEmpty())
        }
        val activatePi = PendingIntent.getBroadcast(
            this,
            notifId + 10_000,
            activateIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val actionLabel = if (matchedCredit != null) "⚡ Activate Plan" else "Activate (${req.priceRs})"
        val builder = NotificationCompat.Builder(this, CHANNEL_RECHARGE)
            .setSmallIcon(R.drawable.ic_color_bolt)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, actionLabel, activatePi)

        nm.notify(notifId, builder.build())
    }

    private fun triggerBackgroundRechargeVoice(
        req: FirebaseUserRepo.RechargeRequest,
        matchedCredit: PaytmCreditEvent?
    ) {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        if (ringerMode == AudioManager.RINGER_MODE_SILENT) return

        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideHelper:AdminRechargeAlert")?.apply {
                setReferenceCounted(false)
                acquire(10_000L)
            }
        }
        runCatching {
            val pattern = longArrayOf(0L, 180L, 90L, 220L)
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(pattern, -1)
                }
            }
        }
        // Only speak recharge alert separately if SoundBox didn't just announce an exact matching credit.
        if (matchedCredit == null && ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            val driverName = req.username.ifBlank { "Driver" }
            val planLabel = req.planLabel.ifBlank { "${req.planDays} Days" }
            mainHandler.post {
                VoiceAnnouncer.get(this).announceRechargeRequest(driverName, req.priceRs, planLabel)
            }
        }
    }

    private fun clearAllRechargeNotifications() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        synchronized(activeNotifIds) {
            activeNotifIds.forEach { id -> nm.cancel(id) }
            activeNotifIds.clear()
        }
    }

    companion object {
        private const val CHANNEL_FG = "admin_soundbox_fg"
        private const val CHANNEL_RECHARGE = "admin_recharge_alerts"
        private const val NOTIF_FG_ID = 7300
        private const val NOTIF_RECHARGE_BASE = 7400
        private const val POLL_INTERVAL_MS = 25_000L
        private const val ALERTED_PREFS = "tf_admin_bg_alerts"
        private const val KEY_ALERTED_SET = "alerted_req_keys"

        const val ACTION_STOP = "com.vasant.cab.ADMIN_SOUNDBOX_STOP"
        const val ACTION_CHECK_RECHARGE_NOW = "com.vasant.cab.ADMIN_CHECK_RECHARGE_NOW"
        const val ACTION_PLAN_ACTIVATED = "com.vasant.cab.ADMIN_PLAN_ACTIVATED"
        const val EXTRA_CREDIT_AMOUNT = "credit_amount"
        const val EXTRA_CREDIT_PAYER = "credit_payer"

        @Volatile var isAdminUiVisible: Boolean = false
        @Volatile private var instance: AdminSoundBoxService? = null

        fun isEligibleAdmin(context: Context): Boolean =
            PaytmNotificationParser.canReadPaytm(context)

        fun notifIdForRequest(reqId: String): Int =
            NOTIF_RECHARGE_BASE + ((reqId.hashCode() and 0x7FFFFFFF) % 500)

        fun markAlertedIfNew(context: Context, reqKey: String): Boolean {
            if (reqKey.isBlank()) return false
            val prefs = context.applicationContext.getSharedPreferences(ALERTED_PREFS, Context.MODE_PRIVATE)
            synchronized(ALERTED_PREFS) {
                val existing = prefs.getStringSet(KEY_ALERTED_SET, emptySet()).orEmpty().toMutableList()
                if (reqKey in existing) return false
                existing.add(reqKey)
                val trimmed = existing.takeLast(50).toSet()
                prefs.edit().putStringSet(KEY_ALERTED_SET, trimmed).apply()
                return true
            }
        }

        fun sync(context: Context) {
            val appCtx = context.applicationContext
            if (!isEligibleAdmin(appCtx)) {
                stop(appCtx)
                return
            }
            runCatching {
                ContextCompat.startForegroundService(
                    appCtx,
                    Intent(appCtx, AdminSoundBoxService::class.java)
                )
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            if (instance != null) {
                runCatching {
                    appCtx.startService(
                        Intent(appCtx, AdminSoundBoxService::class.java).setAction(ACTION_STOP)
                    )
                }
            }
            runCatching { appCtx.stopService(Intent(appCtx, AdminSoundBoxService::class.java)) }
        }

        fun onIncomingCredit(context: Context, event: PaytmCreditEvent) {
            val appCtx = context.applicationContext
            if (!isEligibleAdmin(appCtx)) return
            runCatching {
                ContextCompat.startForegroundService(
                    appCtx,
                    Intent(appCtx, AdminSoundBoxService::class.java)
                        .setAction(ACTION_CHECK_RECHARGE_NOW)
                        .putExtra(EXTRA_CREDIT_AMOUNT, event.amountRs)
                        .putExtra(EXTRA_CREDIT_PAYER, event.payerName)
                )
            }
        }

        private fun scheduleRecoveryAlarm(context: Context) {
            val appCtx = context.applicationContext
            val restart = PendingIntent.getBroadcast(
                appCtx,
                903,
                Intent(appCtx, com.core.helper.StateRecoverReceiver::class.java)
                    .setAction(TurboBootReceiver.ACTION_RECOVER),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching {
                (appCtx.getSystemService(ALARM_SERVICE) as AlarmManager).set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 1_200L,
                    restart
                )
            }
        }
    }
}
