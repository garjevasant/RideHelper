package com.vasant.cab

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.vasant.cab.update.AppUpdater
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Periodic 12-hour background heartbeat while Ride Helper remains installed on the device.
 * Android automatically cancels this persisted job when the app is uninstalled.
 */
class AppHeartbeatJobService : JobService() {
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var destroyed = false

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        if (!AuthSession.isLoggedIn(appCtx) || AuthSession.isSuperAdmin(appCtx)) {
            return false
        }
        val email = AuthSession.email(appCtx)
        if (email.isBlank()) return false

        FirebaseUserRepo.freshIdToken { token ->
            if (destroyed || io.isShutdown) {
                return@freshIdToken
            }
            if (token.isNullOrBlank()) {
                runCatching { jobFinished(params, true) }
                return@freshIdToken
            }
            val submitted = runCatching {
                io.execute {
                try {
                    val prevRenewal = AuthSession.renewalAt(appCtx)
                    val hadPro = AuthSession.hasPro(appCtx)
                    val currentVer = AppUpdater.currentVersionName(appCtx)
                    val outcome = FirebaseUserRepo.verifyAndBindLogin(
                        token,
                        email,
                        AuthSession.username(appCtx),
                        AuthSession.mobile(appCtx),
                        AuthSession.deviceId(appCtx)
                    )
                    if (outcome is LoginOutcome.Success) {
                        val refProfile = ReferralRepo.fetchUserProfile(outcome.user.email).getOrNull()
                        if (refProfile != null) {
                            AuthSession.saveReferralBonusUntil(appCtx, refProfile.welcomeBonusUntil)
                            AuthSession.saveReferralCode(appCtx, refProfile.code)
                        }
                        AuthSession.save(appCtx, outcome.user)
                        TurboRuntime.proUntilAt = AuthSession.renewalAt(appCtx)
                        AppNotifier.notifyPlanActivatedIfNew(appCtx, outcome.user, prevRenewal, hadPro)
                        FirebaseUserRepo.sendAppHeartbeatIfDue(
                            appCtx,
                            token,
                            outcome.user.email,
                            currentVer,
                            outcome.user.appVersion
                        )
                        FirebaseUserRepo.syncDriverHealthIfDue(appCtx, outcome.user.email)
                    } else {
                        FirebaseUserRepo.sendAppHeartbeatIfDue(
                            appCtx,
                            token,
                            email,
                            currentVer,
                            remoteVersion = ""
                        )
                    }
                    jobFinished(params, false)
                } catch (_: Throwable) {
                    runCatching { jobFinished(params, true) }
                }
            }
            }.isSuccess
            if (!submitted && !destroyed) {
                runCatching { jobFinished(params, true) }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    override fun onDestroy() {
        destroyed = true
        io.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 7912

        fun schedule(context: Context) {
            val appCtx = context.applicationContext
            val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val component = ComponentName(appCtx, AppHeartbeatJobService::class.java)
            val existing = js.allPendingJobs.firstOrNull { it.id == JOB_ID }
            if (existing != null && existing.service == component) return
            val intervalMs = TimeUnit.HOURS.toMillis(12)
            val job = JobInfo.Builder(JOB_ID, component)
                .setPeriodic(intervalMs)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build()
            runCatching { js.schedule(job) }
        }
    }
}
