package com.vasant.cab

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/** Speaks ride confirmations and manual-action prompts, muted during active calls. */
class VoiceAnnouncer private constructor(context: Context) : TextToSpeech.OnInitListener {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var initializing = false
    @Volatile private var pending: String? = null
    @Volatile private var lastAnnouncedKey = ""
    @Volatile private var lastAnnouncedAt = 0L
    @Volatile private var lastManualPromptApp = ""
    @Volatile private var lastManualPromptAt = 0L
    @Volatile private var lastRechargeKey = ""
    @Volatile private var lastRechargeAt = 0L

    init {
        initTts()
    }

    private fun initTts() {
        if (tts != null || initializing) return
        initializing = true
        runCatching { tts = TextToSpeech(appContext, this) }
            .onFailure {
                initializing = false
                tts = null
                ready = false
            }
    }

    override fun onInit(status: Int) {
        initializing = false
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            runCatching { engine?.shutdown() }
            tts = null
            ready = false
            return
        }
        runCatching {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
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
                sayInternal(text, retried = true)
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
        mainHandler.post { sayInternal(text, retried = false) }
    }

    private fun sayInternal(text: String, retried: Boolean) {
        if (isOnPhoneCall()) return
        val engine = tts
        if (engine == null || !ready) {
            pending = text
            initTts()
            return
        }
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_NOTIFICATION)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val ok = runCatching {
            engine.speak(text, TextToSpeech.QUEUE_ADD, params, "rh-voice-${System.currentTimeMillis()}") == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        if (!ok) {
            runCatching { engine.shutdown() }
            tts = null
            ready = false
            initializing = false
            if (!retried) {
                pending = text
                initTts()
            }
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
