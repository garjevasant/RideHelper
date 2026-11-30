package com.vasant.cab

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

object LocaleHelper {
    private const val PREF_LOCALE = "rf_locale"
    private const val KEY_LANG = "ui_language"

    const val LANG_EN = "en"
    const val LANG_HI = "hi"
    const val LANG_MR = "mr"

    fun normalize(tag: String?): String = when (tag?.trim()?.lowercase(Locale.ROOT)) {
        LANG_HI -> LANG_HI
        LANG_MR -> LANG_MR
        else -> LANG_EN
    }

    fun currentLanguage(context: Context): String {
        val saved = context.getSharedPreferences(PREF_LOCALE, Context.MODE_PRIVATE)
            .getString(KEY_LANG, "")
            .orEmpty()
        if (saved.isNotBlank()) return normalize(saved)
        val appLocales = AppCompatDelegate.getApplicationLocales()
        if (!appLocales.isEmpty) {
            val lang = appLocales[0]?.language
            if (!lang.isNullOrBlank()) return normalize(lang)
        }
        return LANG_EN
    }

    fun wrapContext(base: Context): Context {
        val lang = currentLanguage(base)
        val locale = Locale.forLanguageTag(lang)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }

    fun applySavedLocale(context: Context) {
        val saved = context.getSharedPreferences(PREF_LOCALE, Context.MODE_PRIVATE)
            .getString(KEY_LANG, "")
            .orEmpty()
        if (saved.isNotBlank()) {
            val normalized = normalize(saved)
            val locale = Locale.forLanguageTag(normalized)
            Locale.setDefault(locale)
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
            .commit()
        val locale = Locale.forLanguageTag(normalized)
        Locale.setDefault(locale)
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(normalized))
        return current != normalized
    }
}
