package com.vasant.cab

import android.app.Application
import android.content.Context
import android.util.Log

class TurboApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(base))
    }

    override fun onCreate() {
        super.onCreate()
        LocaleHelper.applySavedLocale(this)
        reportPendingCrash()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val frames = error.stackTrace.take(6).joinToString(" | ") { el ->
                    "${el.className.removePrefix("com.vasant.cab.")}.${el.methodName}:${el.lineNumber}"
                }
                val summary = "${thread.name}: $error | $frames".take(320)
                getSharedPreferences("rf_diag_crash", MODE_PRIVATE).edit()
                    .putString("last_crash_summary", summary)
                    .commit()
                if (getSharedPreferences("turbo_settings", MODE_PRIVATE).getBoolean("crash_reporting_opt_in", false)) {
                    getSharedPreferences("turbo_settings", MODE_PRIVATE).edit()
                        .putString("last_crash", "${thread.name}: ${Log.getStackTraceString(error)}")
                        .apply()
                }
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun reportPendingCrash() {
        runCatching {
            val prefs = getSharedPreferences("rf_diag_crash", MODE_PRIVATE)
            val summary = prefs.getString("last_crash_summary", null) ?: return
            prefs.edit().remove("last_crash_summary").apply()
            FirebaseUserRepo.recordDiagnosticEvent(
                context = this,
                app = "App",
                fare = 0.0,
                reason = "CRASH: $summary"
            )
        }
    }
}
