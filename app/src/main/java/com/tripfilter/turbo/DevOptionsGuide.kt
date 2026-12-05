package com.vasant.cab

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import java.util.Locale

/**
 * OEM/ROM-aware Developer Options opener and tap-instruction helper (Xiaomi/HyperOS, Samsung,
 * Vivo/iQOO, OPPO/OnePlus/realme, Infinix/Tecno, Asus, AOSP).
 */
object DevOptionsGuide {
    private const val SAMSUNG_SOFTWARE = "com.android.settings.Settings\$SoftwareInformationActivity"

    fun detectRom(): String {
        val mfg = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        val combined = "$mfg $brand".lowercase(Locale.ROOT)
        return when {
            combined.contains("xiaomi") || combined.contains("redmi") || combined.contains("poco") -> "xiaomi"
            combined.contains("samsung") -> "samsung"
            combined.contains("oneplus") || combined.contains("oppo") || combined.contains("realme") -> "oplus"
            combined.contains("vivo") || combined.contains("iqoo") -> "vivo"
            combined.contains("infinix") || combined.contains("tecno") || combined.contains("itel") -> "transsion"
            combined.contains("asus") -> "asus"
            else -> "aosp"
        }
    }

    fun tapHint(): String = when (detectRom()) {
        "xiaomi" -> "Tap \"OS version\" or \"MIUI version\" 7 times"
        "samsung" -> "Tap \"Build number\" 7 times"
        "oplus" -> "Tap \"Version\" → \"Version No.\" / \"Build number\" 7 times"
        "vivo" -> "Tap \"Software version\" (in Version info) 7 times"
        "transsion" -> "Open My phone → tap \"Build number\" 7 times"
        else -> "Tap \"Build number\" 7 times"
    }

    fun openAboutPhone(context: Context) {
        val rom = detectRom()
        var opened = false
        if (rom == "samsung") {
            opened = runCatching {
                val intent = highlightIntent(Intent.ACTION_MAIN, "build_number").apply {
                    component = ComponentName("com.android.settings", SAMSUNG_SOFTWARE)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
        if (!opened) {
            opened = runCatching {
                context.startActivity(highlightIntent(Settings.ACTION_DEVICE_INFO_SETTINGS, "build_number"))
                true
            }.getOrDefault(false)
        }
        if (!opened) {
            opened = runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
        }
        if (opened) {
            Toast.makeText(context, tapHint(), Toast.LENGTH_LONG).show()
        }
    }

    private fun highlightIntent(action: String, key: String): Intent {
        return Intent(action).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val args = Bundle().apply { putString(":settings:fragment_args_key", key) }
            putExtra(":settings:fragment_args_key", key)
            putExtra(":settings:show_fragment_args", args)
        }
    }
}
