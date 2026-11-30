package com.vasant.cab

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

object LocaleHelper {
    private const val PREF_LOCALE = "rf_locale"
    private const val KEY_LANG = "ui_language"

    const val LANG_EN = "en"
    const val LANG_HI = "hi"
    const val LANG_MR = "mr"

    fun normalize(tag: String?): String = when (tag?.trim()?.lowercase()) {
        LANG_HI -> LANG_HI
        LANG_MR -> LANG_MR
        else -> LANG_EN
    }

    fun currentLanguage(context: Context): String {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        if (!appLocales.isEmpty) {
            val lang = appLocales[0]?.language
            if (!lang.isNullOrBlank()) return normalize(lang)
        }
        val saved = context.getSharedPreferences(PREF_LOCALE, Context.MODE_PRIVATE)
            .getString(KEY_LANG, LANG_EN)
        return normalize(saved)
    }

    fun applySavedLocale(context: Context) {
        val saved = context.getSharedPreferences(PREF_LOCALE, Context.MODE_PRIVATE)
            .getString(KEY_LANG, "")
            .orEmpty()
        if (saved.isNotBlank()) {
            val normalized = normalize(saved)
            val current = AppCompatDelegate.getApplicationLocales()
            val curLang = if (!current.isEmpty) current[0]?.language else null
            if (curLang != normalized) {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(normalized))
            }
        }
    }

    fun setLanguage(context: Context, langCode: String): Boolean {
        val normalized = normalize(langCode)
        val current = currentLanguage(context)
        context.getSharedPreferences(PREF_LOCALE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANG, normalized)
            .apply()
        if (current == normalized && !AppCompatDelegate.getApplicationLocales().isEmpty) {
            return false
        }
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(normalized))
        return true
    }
}
