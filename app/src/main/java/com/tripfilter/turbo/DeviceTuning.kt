package com.vasant.cab

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import java.util.Locale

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

    /** Sets animation scales to 0 for faster offer card rendering via WRITE_SECURE_SETTINGS or HelperTap fallback. */
    fun applyFastTransitions(context: Context): Boolean {
        val canDirect = canWriteSecureSettings(context)
        if (!canDirect && !HelperTap.available()) return false
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cr = context.contentResolver
        var ok = true
        for (key in SCALE_KEYS) {
            if (!sp.contains("orig_$key")) {
                val cur = runCatching { Settings.Global.getString(cr, key) }.getOrNull().orEmpty().ifBlank { "1.0" }
                sp.edit().putString("orig_$key", cur).apply()
            }
            val wrote = (canDirect && runCatching { Settings.Global.putString(cr, key, "0") }.getOrDefault(false)) ||
                HelperTap.setting(key, "0")
            if (!wrote) ok = false
        }
        return ok
    }

    /** Restores user's original animation scales saved before fast mode was applied. */
    fun restoreTransitions(context: Context): Boolean {
        val canDirect = canWriteSecureSettings(context)
        if (!canDirect && !HelperTap.available()) return false
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cr = context.contentResolver
        var any = false
        for (key in SCALE_KEYS) {
            val orig = sp.getString("orig_$key", null) ?: continue
            val wrote = (canDirect && runCatching { Settings.Global.putString(cr, key, orig) }.getOrDefault(false)) ||
                HelperTap.setting(key, orig)
            if (wrote) {
                any = true
            }
        }
        return any
    }

    private fun sysProp(name: String): String = runCatching {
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
        uberGapMs = uberGapMs.coerceIn(15L, 500L),
        uberHoldMs = uberHoldMs.coerceIn(10, 120),
        uberMaxTaps = uberMaxTaps.coerceIn(1, 30),
        uberBackup1Ms = uberBackup1Ms.coerceIn(10L, 250L),
        olaGapMs = olaGapMs.coerceIn(40L, 600L),
        olaHoldMs = olaHoldMs.coerceIn(10, 120),
        olaMaxTaps = olaMaxTaps.coerceIn(1, 20),
        rapidoGapMs = rapidoGapMs.coerceIn(15L, 500L),
        rapidoHoldMs = rapidoHoldMs.coerceIn(10, 120),
        rapidoMaxTaps = rapidoMaxTaps.coerceIn(1, 30),
        btGapMs = btGapMs.coerceIn(40L, 600L),
        btHoldMs = btHoldMs.coerceIn(10, 120),
        btMaxTaps = btMaxTaps.coerceIn(1, 20)
    )

    companion object {
        const val DEFAULT_UBER_GAP_MS = 40L
        const val DEFAULT_UBER_HOLD_MS = 25
        const val DEFAULT_UBER_MAX_TAPS = 20
        const val DEFAULT_UBER_BACKUP1_MS = 18L

        const val DEFAULT_OLA_GAP_MS = 200L
        const val DEFAULT_OLA_HOLD_MS = 35
        const val DEFAULT_OLA_MAX_TAPS = 6

        const val DEFAULT_RAPIDO_GAP_MS = 40L
        const val DEFAULT_RAPIDO_HOLD_MS = 22
        const val DEFAULT_RAPIDO_MAX_TAPS = 20

        const val DEFAULT_BT_GAP_MS = 250L
        const val DEFAULT_BT_HOLD_MS = 35
        const val DEFAULT_BT_MAX_TAPS = 8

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
