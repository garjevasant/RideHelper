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
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (getSharedPreferences("turbo_settings", MODE_PRIVATE).getBoolean("crash_reporting_opt_in", false)) {
                getSharedPreferences("turbo_settings", MODE_PRIVATE).edit()
                    .putString("last_crash", "${thread.name}: ${Log.getStackTraceString(error)}")
                    .apply()
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
