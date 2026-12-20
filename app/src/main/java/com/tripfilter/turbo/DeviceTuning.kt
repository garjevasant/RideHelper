package com.vasant.cab

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.Window
import java.util.Locale
import kotlin.math.roundToInt

/** Detects device ROM family and manages transition animation scales when WRITE_SECURE_SETTINGS is available. */
object DeviceTuning {
    const val ROM_HYPEROS = "hyperos"
    const val ROM_MIUI = "miui"
    const val ROM_SAMSUNG = "samsung"
    const val ROM_OPLUS = "oplus"
    const val ROM_VIVO = "vivo"
    const val ROM_TRANSSION = "transsion"
    const val ROM_ASUS = "asus"
    const val ROM_AOSP = "aosp"

    private const val PREFS = "rf_anim_scales"
    private val SCALE_KEYS = arrayOf(
        "window_animation_scale",
        "transition_animation_scale",
        "animator_duration_scale"
    )
    private val REFRESH_KEYS = arrayOf(
        "min_refresh_rate",
        "peak_refresh_rate"
    )
    private val FAST_GLOBAL_SETTINGS = arrayOf(
        "mobile_data_always_active" to "1",
        "wifi_scan_throttle_enabled" to "0",
        "cached_apps_freezer" to "disabled",
        "settings_enable_monitor_phantom_procs" to "false"
    )

    fun detectRom(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
        hyperOsVer: String = sysProp("ro.mi.os.version.name"),
        miuiVer: String = sysProp("ro.miui.ui.version.name")
    ): String {
        if (hyperOsVer.isNotBlank()) return ROM_HYPEROS
        if (miuiVer.isNotBlank()) return ROM_MIUI
        val lower = "$manufacturer $brand".lowercase(Locale.ROOT)
        return when {
            lower.contains("xiaomi") || lower.contains("redmi") || lower.contains("poco") -> ROM_HYPEROS
            lower.contains("samsung") -> ROM_SAMSUNG
            lower.contains("oneplus") || lower.contains("oppo") || lower.contains("realme") -> ROM_OPLUS
            lower.contains("vivo") || lower.contains("iqoo") -> ROM_VIVO
            lower.contains("tecno") || lower.contains("infinix") || lower.contains("itel") -> ROM_TRANSSION
            lower.contains("asus") -> ROM_ASUS
            else -> ROM_AOSP
        }
    }

    fun canWriteSecureSettings(context: Context): Boolean = runCatching {
        context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    internal fun fastScaleValueFor(key: String): String =
        if (key == "animator_duration_scale") "0.05" else "0"

    /** Sets window/transition scales to 0 and animator scale to 0.05 so call banners/InCallUI animators never stall. */
    fun applyFastTransitions(context: Context): Boolean {
        val canDirect = canWriteSecureSettings(context)
        val helperReady = HelperTap.available()
        var animOk = canDirect || helperReady
        if (animOk) {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val cr = context.contentResolver
            for (key in SCALE_KEYS) {
                if (!sp.contains("orig_$key")) {
                    val cur = runCatching { Settings.Global.getString(cr, key) }.getOrNull().orEmpty().ifBlank { "1.0" }
                    sp.edit().putString("orig_$key", cur).apply()
                }
                val desired = fastScaleValueFor(key)
                val wrote = (canDirect && runCatching { Settings.Global.putString(cr, key, desired) }.getOrDefault(false)) ||
                    HelperTap.setting(key, desired)
                if (!wrote) animOk = false
            }
        }
        val hzOk = applyMaxRefreshRate(context)
        val netOk = applyFastNetworkAndPower(context)
        return animOk || hzOk || netOk
    }

    /** Restores user's original animation scales and refresh rate saved before fast mode was applied. */
    fun restoreTransitions(context: Context): Boolean {
        val canDirect = canWriteSecureSettings(context)
        val helperReady = HelperTap.available()
        var any = false
        if (canDirect || helperReady) {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val cr = context.contentResolver
            for (key in SCALE_KEYS) {
                val orig = sp.getString("orig_$key", null) ?: continue
                val wrote = (canDirect && runCatching { Settings.Global.putString(cr, key, orig) }.getOrDefault(false)) ||
                    HelperTap.setting(key, orig)
                if (wrote) any = true
            }
        }
        if (restoreRefreshRate(context)) any = true
        if (restoreFastNetworkAndPower(context)) any = true
        return any
    }

    /** Keeps mobile data active, disables Wi-Fi scan throttling, and disables cached app freezing. */
    fun applyFastNetworkAndPower(context: Context): Boolean {
        val canDirect = canWriteSecureSettings(context)
        val helperReady = HelperTap.available()
        if (!canDirect && !helperReady) return false
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cr = context.contentResolver
        var any = false
        for ((key, desired) in FAST_GLOBAL_SETTINGS) {
            if (key == "cached_apps_freezer" && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) continue
            if (key == "settings_enable_monitor_phantom_procs" && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) continue
            if (!canDirect && key == "cached_apps_freezer" && HelperTap.version() < 4) continue
            if (!sp.contains("orig_$key")) {
                val cur = runCatching { Settings.Global.getString(cr, key) }.getOrNull().orEmpty()
                if (cur.isNotBlank()) sp.edit().putString("orig_$key", cur).apply()
            }
            val wrote = (canDirect && runCatching { Settings.Global.putString(cr, key, desired) }.getOrDefault(false)) ||
                HelperTap.setting(key, desired)
            if (wrote) any = true
        }
        return any
    }

    fun restoreFastNetworkAndPower(context: Context): Boolean {
        val canDirect = canWriteSecureSettings(context)
        val helperReady = HelperTap.available()
        if (!canDirect && !helperReady) return false
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cr = context.contentResolver
        var any = false
        for ((key, _) in FAST_GLOBAL_SETTINGS) {
            if (key == "settings_enable_monitor_phantom_procs") continue
            val orig = sp.getString("orig_$key", null) ?: continue
            if (!canDirect && key == "cached_apps_freezer" && HelperTap.version() < 4) continue
            val wrote = (canDirect && runCatching { Settings.Global.putString(cr, key, orig) }.getOrDefault(false)) ||
                HelperTap.setting(key, orig)
            if (wrote) any = true
        }
        return any
    }

    fun maxDisplayMode(context: Context): Display.Mode? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val current = display.mode ?: return null
        val modes = display.supportedModes ?: return current
        val sameRes = modes.filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }
        val pool = if (sameRes.isNotEmpty()) sameRes else modes.toList()
        return pool.maxByOrNull { it.refreshRate } ?: current
    }

    fun maxRefreshRateHz(context: Context): Float {
        return maxDisplayMode(context)?.refreshRate ?: 60f
    }

    fun currentRefreshRateHz(context: Context): Float {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return 60f
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return 60f
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            display.mode?.refreshRate ?: display.refreshRate
        } else {
            @Suppress("DEPRECATION")
            display.refreshRate
        }
    }

    /** Locks an Activity window to the highest supported refresh rate mode on 90/120/144Hz displays. */
    fun applyWindowMaxRefreshRate(window: Window) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val mode = maxDisplayMode(window.context) ?: return
        if (mode.refreshRate <= 60.5f) return
        val lp = window.attributes
        if (lp.preferredDisplayModeId != mode.modeId || lp.preferredRefreshRate != mode.refreshRate) {
            lp.preferredDisplayModeId = mode.modeId
            lp.preferredRefreshRate = mode.refreshRate
            window.attributes = lp
        }
    }

    /** Sets system min/peak refresh rate to the display's max Hz when WRITE_SETTINGS or TapDaemon is available. */
    fun applyMaxRefreshRate(context: Context): Boolean {
        val maxHz = maxRefreshRateHz(context)
        if (maxHz <= 60.5f) return false
        val canSys = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(context)
        val canDaemon = HelperTap.available() && HelperTap.version() >= 3
        if (!canSys && !canDaemon) return false
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cr = context.contentResolver
        val hzIntStr = maxHz.roundToInt().toString()
        val hzFloatStr = "$hzIntStr.0"
        var anyWritten = false
        for (key in REFRESH_KEYS) {
            if (!sp.contains("orig_$key")) {
                val cur = runCatching { Settings.System.getString(cr, key) }.getOrNull().orEmpty()
                if (cur.isNotBlank()) sp.edit().putString("orig_$key", cur).apply()
            }
            val wrote = (canSys && runCatching { Settings.System.putString(cr, key, hzFloatStr) }.getOrDefault(false)) ||
                (canDaemon && HelperTap.settingSystem(key, hzFloatStr))
            if (wrote) anyWritten = true
        }
        val rom = detectRom()
        if (rom == ROM_HYPEROS || rom == ROM_MIUI) {
            val key = "user_refresh_rate"
            if (!sp.contains("orig_$key")) {
                val cur = runCatching { Settings.System.getString(cr, key) }.getOrNull().orEmpty()
                if (cur.isNotBlank()) sp.edit().putString("orig_$key", cur).apply()
            }
            val wrote = (canSys && runCatching { Settings.System.putString(cr, key, hzIntStr) }.getOrDefault(false)) ||
                (canDaemon && HelperTap.settingSystem(key, hzIntStr))
            if (wrote) anyWritten = true
        }
        return anyWritten
    }

    fun restoreRefreshRate(context: Context): Boolean {
        val canSys = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(context)
        val canDaemon = HelperTap.available() && HelperTap.version() >= 3
        if (!canSys && !canDaemon) return false
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cr = context.contentResolver
        var any = false
        for (key in REFRESH_KEYS + "user_refresh_rate") {
            val orig = sp.getString("orig_$key", null) ?: continue
            val wrote = (canSys && runCatching { Settings.System.putString(cr, key, orig) }.getOrDefault(false)) ||
                (canDaemon && HelperTap.settingSystem(key, orig))
            if (wrote) any = true
        }
        return any
    }

    internal fun sysProp(name: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        cls.getMethod("get", String::class.java).invoke(null, name) as? String ?: ""
    }.getOrDefault("")
}

/** Persists and applies remote-tuned per-app tap speeds with safe clamping and best-default reset. */
data class RemoteSpeedConfig(
    val uberGapMs: Long = DEFAULT_UBER_GAP_MS,
    val uberHoldMs: Int = DEFAULT_UBER_HOLD_MS,
    val uberMaxTaps: Int = DEFAULT_UBER_MAX_TAPS,
    val uberBackup1Ms: Long = DEFAULT_UBER_BACKUP1_MS,
    val olaGapMs: Long = DEFAULT_OLA_GAP_MS,
    val olaHoldMs: Int = DEFAULT_OLA_HOLD_MS,
    val olaMaxTaps: Int = DEFAULT_OLA_MAX_TAPS,
    val rapidoGapMs: Long = DEFAULT_RAPIDO_GAP_MS,
    val rapidoHoldMs: Int = DEFAULT_RAPIDO_HOLD_MS,
    val rapidoMaxTaps: Int = DEFAULT_RAPIDO_MAX_TAPS,
    val btGapMs: Long = DEFAULT_BT_GAP_MS,
    val btHoldMs: Int = DEFAULT_BT_HOLD_MS,
    val btMaxTaps: Int = DEFAULT_BT_MAX_TAPS,
    val updatedAt: Long = 0L
) {
    fun clamped(): RemoteSpeedConfig = copy(
        uberGapMs = uberGapMs.coerceIn(10L, 500L),
        uberHoldMs = uberHoldMs.coerceIn(8, 120),
        uberMaxTaps = uberMaxTaps.coerceIn(1, 30),
        uberBackup1Ms = uberBackup1Ms.coerceIn(6L, 250L),
        olaGapMs = olaGapMs.coerceIn(15L, 600L),
        olaHoldMs = olaHoldMs.coerceIn(8, 120),
        olaMaxTaps = olaMaxTaps.coerceIn(1, 20),
        rapidoGapMs = rapidoGapMs.coerceIn(10L, 500L),
        rapidoHoldMs = rapidoHoldMs.coerceIn(8, 120),
        rapidoMaxTaps = rapidoMaxTaps.coerceIn(1, 30),
        btGapMs = btGapMs.coerceIn(15L, 600L),
        btHoldMs = btHoldMs.coerceIn(8, 120),
        btMaxTaps = btMaxTaps.coerceIn(1, 20)
    )

    companion object {
        const val DEFAULT_UBER_GAP_MS = 15L
        const val DEFAULT_UBER_HOLD_MS = 14
        const val DEFAULT_UBER_MAX_TAPS = 24
        const val DEFAULT_UBER_BACKUP1_MS = 10L

        const val DEFAULT_OLA_GAP_MS = 15L
        const val DEFAULT_OLA_HOLD_MS = 12
        const val DEFAULT_OLA_MAX_TAPS = 16

        const val DEFAULT_RAPIDO_GAP_MS = 15L
        const val DEFAULT_RAPIDO_HOLD_MS = 12
        const val DEFAULT_RAPIDO_MAX_TAPS = 24

        const val DEFAULT_BT_GAP_MS = 45L
        const val DEFAULT_BT_HOLD_MS = 16
        const val DEFAULT_BT_MAX_TAPS = 12

        private const val PREFS = "rf_remote_speed"

        fun defaults() = RemoteSpeedConfig()

        fun loadAndApply(context: Context): RemoteSpeedConfig {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val cfg = RemoteSpeedConfig(
                uberGapMs = sp.getLong("uberGapMs", DEFAULT_UBER_GAP_MS),
                uberHoldMs = sp.getInt("uberHoldMs", DEFAULT_UBER_HOLD_MS),
                uberMaxTaps = sp.getInt("uberMaxTaps", DEFAULT_UBER_MAX_TAPS),
                uberBackup1Ms = sp.getLong("uberBackup1Ms", DEFAULT_UBER_BACKUP1_MS),
                olaGapMs = sp.getLong("olaGapMs", DEFAULT_OLA_GAP_MS),
                olaHoldMs = sp.getInt("olaHoldMs", DEFAULT_OLA_HOLD_MS),
                olaMaxTaps = sp.getInt("olaMaxTaps", DEFAULT_OLA_MAX_TAPS),
                rapidoGapMs = sp.getLong("rapidoGapMs", DEFAULT_RAPIDO_GAP_MS),
                rapidoHoldMs = sp.getInt("rapidoHoldMs", DEFAULT_RAPIDO_HOLD_MS),
                rapidoMaxTaps = sp.getInt("rapidoMaxTaps", DEFAULT_RAPIDO_MAX_TAPS),
                btGapMs = sp.getLong("btGapMs", DEFAULT_BT_GAP_MS),
                btHoldMs = sp.getInt("btHoldMs", DEFAULT_BT_HOLD_MS),
                btMaxTaps = sp.getInt("btMaxTaps", DEFAULT_BT_MAX_TAPS),
                updatedAt = sp.getLong("updatedAt", 0L)
            ).clamped()
            TapPolicy.applyRemote(cfg)
            return cfg
        }

        fun saveAndApply(context: Context, raw: RemoteSpeedConfig): RemoteSpeedConfig {
            val cfg = raw.clamped()
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong("uberGapMs", cfg.uberGapMs)
                .putInt("uberHoldMs", cfg.uberHoldMs)
                .putInt("uberMaxTaps", cfg.uberMaxTaps)
                .putLong("uberBackup1Ms", cfg.uberBackup1Ms)
                .putLong("olaGapMs", cfg.olaGapMs)
                .putInt("olaHoldMs", cfg.olaHoldMs)
                .putInt("olaMaxTaps", cfg.olaMaxTaps)
                .putLong("rapidoGapMs", cfg.rapidoGapMs)
                .putInt("rapidoHoldMs", cfg.rapidoHoldMs)
                .putInt("rapidoMaxTaps", cfg.rapidoMaxTaps)
                .putLong("btGapMs", cfg.btGapMs)
                .putInt("btHoldMs", cfg.btHoldMs)
                .putInt("btMaxTaps", cfg.btMaxTaps)
                .putLong("updatedAt", cfg.updatedAt)
                .apply()
            TapPolicy.applyRemote(cfg)
            return cfg
        }
    }
}
