package com.vasant.cab

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors

/**
 * Handles 1-tap "⚡ Activate Plan" directly from the Admin background recharge notification
 * even when SuperAdminActivity is closed or minimised.
 */
class AdminPlanActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_ACTIVATE_RECHARGE) return
        val appCtx = context.applicationContext
        if (!AuthSession.isLoggedIn(appCtx) || !AuthSession.isSuperAdmin(appCtx)) return

        val reqId = intent.getStringExtra(EXTRA_REQ_ID).orEmpty()
        val email = intent.getStringExtra(EXTRA_EMAIL).orEmpty()
        val username = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
        val planDays = intent.getIntExtra(EXTRA_PLAN_DAYS, 0)
        val planLabel = intent.getStringExtra(EXTRA_PLAN_LABEL).orEmpty().ifBlank { "$planDays Days" }
        val priceRs = intent.getIntExtra(EXTRA_PRICE_RS, 0)
        val creditId = intent.getStringExtra(EXTRA_CREDIT_ID).orEmpty()
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, AdminSoundBoxService.notifIdForRequest(reqId))
        if (reqId.isBlank() || email.isBlank() || planDays <= 0) return

        val pendingResult = goAsync()
        val io = Executors.newSingleThreadExecutor()
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) {
                postOutcomeNotification(appCtx, notifId, "❌ Activation Failed", "Admin session expired. Open app to retry.")
                pendingResult.finish()
                io.shutdown()
                return@freshIdToken
            }
            io.execute {
                try {
                    val now = System.currentTimeMillis()
                    val adminEmail = AuthSession.email(appCtx)
                    val matchedUser = FirebaseUserRepo.listUsers(token, adminEmail).getOrNull()
                        ?.firstOrNull { it.email.equals(email, ignoreCase = true) }
                    val base = if (matchedUser != null && matchedUser.renewalAt > now) matchedUser.renewalAt else now
                    val expiry = ProPlans.expiryFrom(base, planDays)

                    val subErr = FirebaseUserRepo.setSubscription(token, adminEmail, email, now, expiry)
                    val reqErr = if (subErr == null) {
                        FirebaseUserRepo.resolveRechargeRequest(token, adminEmail, reqId, "APPROVED")
                    } else null
                    val refReward = if (subErr == null) {
                        ReferralRepo.grantFirstActivationBonusIfEligible(token, adminEmail, email, username, now)
                    } else null

                    if (subErr == null && creditId.isNotBlank()) {
                        PaytmPaymentStore.markMatched(appCtx, creditId, email, now)
                    }

                    val driverLabel = username.ifBlank { email }
                    if (subErr == null) {
                        val bonusNote = if (refReward != null && refReward.error == null) {
                            " (+3d bonus to ${refReward.referrerName})"
                        } else ""
                        val statusSuffix = if (reqErr != null) " (request sync pending)" else ""
                        postOutcomeNotification(
                            appCtx,
                            notifId,
                            "✅ Activated $planLabel (₹$priceRs)",
                            "$driverLabel is now Pro$bonusNote$statusSuffix"
                        )
                        appCtx.sendBroadcast(
                            Intent(AdminSoundBoxService.ACTION_PLAN_ACTIVATED).setPackage(appCtx.packageName)
                        )
                        AdminSoundBoxService.sync(appCtx)
                    } else {
                        postOutcomeNotification(appCtx, notifId, "❌ Activation Failed", subErr)
                    }
                } finally {
                    pendingResult.finish()
                    io.shutdown()
                }
            }
        }
    }

    private fun postOutcomeNotification(context: Context, notifId: Int, title: String, body: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val openPi = PendingIntent.getActivity(
            context,
            notifId,
            Intent(context, SuperAdminActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, "admin_recharge_alerts")
            .setSmallIcon(R.drawable.ic_color_bolt)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
        nm.notify(notifId, notif)
    }

    companion object {
        const val ACTION_ACTIVATE_RECHARGE = "com.vasant.cab.ADMIN_ACTIVATE_RECHARGE"
        const val EXTRA_NOTIF_ID = "notif_id"
        const val EXTRA_REQ_ID = "req_id"
        const val EXTRA_EMAIL = "email"
        const val EXTRA_USERNAME = "username"
        const val EXTRA_PLAN_DAYS = "plan_days"
        const val EXTRA_PLAN_LABEL = "plan_label"
        const val EXTRA_PRICE_RS = "price_rs"
        const val EXTRA_CREDIT_ID = "credit_id"
    }
}
