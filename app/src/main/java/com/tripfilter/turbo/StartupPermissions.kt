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
    private const val KEY_STARTUP_OEM_ASKED = "startup_oem_autostart_v1"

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
        if (AccessibilityAlertManager.isBatteryExemptSatisfied(activity)) return
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_STARTUP_BATTERY_ASKED, false)) return
        prefs.edit().putBoolean(KEY_STARTUP_BATTERY_ASKED, true).apply()
        AccessibilityAlertManager.markBatteryPromptOpened(activity)
        runCatching {
            activity.startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${activity.packageName}")
                )
            )
        }.onFailure {
            openOemAutostartOrBatterySettings(activity, fallbackToAppInfo = false)
        }
    }

    private fun promptOemAutostartOnce(activity: Activity) {
        val brand = android.os.Build.MANUFACTURER.orEmpty().lowercase(java.util.Locale.ROOT)
        val needsOem = brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ||
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") ||
            brand.contains("vivo") || brand.contains("iqoo")
        if (!needsOem) return
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_STARTUP_OEM_ASKED, false)) return
        prefs.edit().putBoolean(KEY_STARTUP_OEM_ASKED, true).apply()
        openOemAutostartOrBatterySettings(activity, fallbackToAppInfo = false)
    }

    fun openOemAutostartOrBatterySettings(context: Context, fallbackToAppInfo: Boolean = true): Boolean {
        val intents = listOf(
            Intent().setComponent(android.content.ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
            Intent().setComponent(android.content.ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
            Intent().setComponent(android.content.ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
            Intent().setComponent(android.content.ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")),
            Intent().setComponent(android.content.ComponentName("com.samsung.android.sm", "com.samsung.android.sm.battery.ui.BatteryActivity")),
            Intent().setComponent(android.content.ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"))
        )
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = context.packageManager.resolveActivity(intent, 0)
            if (resolved != null && runCatching { context.startActivity(intent) }.isSuccess) {
                return true
            }
        }
        if (fallbackToAppInfo) {
            return runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
        }
        return false
    }
}
