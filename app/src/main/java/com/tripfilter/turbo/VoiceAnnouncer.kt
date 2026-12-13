package com.vasant.cab

import android.content.Context
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/** Speaks ride confirmations and manual-action prompts, muted during active calls. */
class VoiceAnnouncer private constructor(context: Context) : TextToSpeech.OnInitListener {
    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var pending: String? = null
    @Volatile private var lastAnnouncedKey = ""
    @Volatile private var lastAnnouncedAt = 0L
    @Volatile private var lastManualPromptApp = ""
    @Volatile private var lastManualPromptAt = 0L
    @Volatile private var lastRechargeKey = ""
    @Volatile private var lastRechargeAt = 0L

    init {
        runCatching { tts = TextToSpeech(appContext, this) }
    }

    override fun onInit(status: Int) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            tts = null
            return
        }
        runCatching {
            val langRes = engine.setLanguage(Locale("en", "IN"))
            if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.US)
            }
            val bestVoice: Voice? = engine.voices
                ?.filter { v ->
                    v.locale?.language == "en" &&
                        v.name.lowercase(Locale.ROOT).let { n -> n.contains("female") && !n.contains("male ") }
                }
                ?.sortedByDescending { if (it.locale?.country == "IN") 1 else 0 }
                ?.firstOrNull()
            if (bestVoice != null) {
                engine.voice = bestVoice
            }
            engine.setPitch(1.2f)
            engine.setSpeechRate(0.95f)
            ready = true
            pending?.let { text ->
                pending = null
                say(text)
            }
        }
    }

    private fun isOnPhoneCall(): Boolean {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return when (am.mode) {
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_RINGTONE -> true
            else -> false
        }
    }

    fun announceAccepted(appLabel: String, fare: Double) {
        if (isOnPhoneCall()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val key = "${appLabel.lowercase(Locale.ROOT)}:${fare.toInt()}"
        if (key == lastAnnouncedKey && now - lastAnnouncedAt < 15_000L) return
        lastAnnouncedKey = key
        lastAnnouncedAt = now
        val msg = if (fare > 0.0) {
            "Trip confirmed! $appLabel ${fare.toInt()} rupees"
        } else {
            "Trip confirmed! $appLabel"
        }
        say(msg)
    }

    fun announceManualAccept(appLabel: String) {
        if (isOnPhoneCall()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val key = appLabel.lowercase(Locale.ROOT)
        if (key == lastManualPromptApp && now - lastManualPromptAt < 15_000L) return
        lastManualPromptApp = key
        lastManualPromptAt = now
        say("$appLabel ride. Tap accept now")
    }

    /** Announces incoming driver recharge request with driver name and rupee amount for Admin. */
    fun announceRechargeRequest(driverName: String, amountRs: Int, planLabel: String = "") {
        if (isOnPhoneCall()) return
        val cleanName = driverName.trim().replace(Regex("\\s+"), " ").ifBlank { "Driver" }
        val now = android.os.SystemClock.elapsedRealtime()
        val key = "${cleanName.lowercase(Locale.ROOT)}:$amountRs"
        if (key == lastRechargeKey && now - lastRechargeAt < 20_000L) return
        lastRechargeKey = key
        lastRechargeAt = now
        val planPart = planLabel.trim().takeIf { it.isNotEmpty() }?.let { " for $it plan" }.orEmpty()
        val msg = if (amountRs > 0) {
            "Payment alert! $cleanName paid $amountRs rupees$planPart"
        } else {
            "Payment alert from $cleanName$planPart"
        }
        say(msg)
    }

    fun say(text: String) {
        if (isOnPhoneCall()) return
        val engine = tts ?: return
        if (!ready) {
            pending = text
            return
        }
        runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "rh-trip-accepted")
        }
    }

    companion object {
        @Volatile private var instance: VoiceAnnouncer? = null

        fun get(context: Context): VoiceAnnouncer =
            instance ?: synchronized(this) {
                instance ?: VoiceAnnouncer(context.applicationContext).also { instance = it }
            }
    }
}
