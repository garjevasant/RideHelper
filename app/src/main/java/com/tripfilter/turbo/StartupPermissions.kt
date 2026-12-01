package com.vasant.cab

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

object StartupPermissions {
    const val REQ_CODE_STARTUP = 41
    private const val PREFS = "turbo_settings"
    private const val KEY_STARTUP_PERMS_ASKED = "startup_perms_asked_v1"
    private const val KEY_STARTUP_BATTERY_ASKED = "startup_battery_asked_v1"

    fun requestOnFirstLaunch(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val missingRuntime = missingRuntimePermissions(activity)
        if (missingRuntime.isNotEmpty() && !prefs.getBoolean(KEY_STARTUP_PERMS_ASKED, false)) {
            prefs.edit().putBoolean(KEY_STARTUP_PERMS_ASKED, true).apply()
            activity.requestPermissions(missingRuntime.toTypedArray(), REQ_CODE_STARTUP)
            return
        }
        promptBatteryOnce(activity)
    }

    fun onRequestPermissionsResult(activity: Activity, requestCode: Int) {
        if (requestCode == REQ_CODE_STARTUP) {
            promptBatteryOnce(activity)
        }
    }

    fun missingRuntimePermissions(context: Context): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33) {
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        return context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    private fun promptBatteryOnce(activity: Activity) {
        if (isIgnoringBatteryOptimizations(activity)) return
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_STARTUP_BATTERY_ASKED, false)) return
        prefs.edit().putBoolean(KEY_STARTUP_BATTERY_ASKED, true).apply()
        runCatching {
            activity.startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${activity.packageName}")
                )
            )
        }
    }
}
