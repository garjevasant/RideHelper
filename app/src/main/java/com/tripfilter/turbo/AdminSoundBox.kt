package com.vasant.cab

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/**
 * Admin-only PhonePe SoundBox:
 * - Speaks payer name + rupee amount in Hindi or English (follows app language by default,
 *   or explicit Hindi / English override from Admin home).
 * - Triggers haptic vibration pulse + crisp chime before speech.
 * - Holds short WakeLock, AudioFocus, and auto-rebinds dead TTS binders so audio works smoothly
 *   even when Admin UI is minimised, closed, or screen is off.
 * - Respects phone ringer mode: silent -> no audio/no vibrate; vibrate -> vibrate only;
 *   normal -> vibrate + chime + voice (muted during phone calls).
 */
object AdminSoundBox {
    private const val PREFS = "tf_admin_soundbox"
    private const val KEY_ENABLED = "soundbox_enabled"
    private const val KEY_LANG_MODE = "soundbox_lang_mode"
    private const val KEY_TXNS_EXPANDED = "soundbox_txns_expanded"

    const val MODE_AUTO = "auto"
    const val MODE_HI = "hi"
    const val MODE_EN = "en"

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var ttsInitializing = false
    private val pendingQueue = ArrayDeque<PendingSpeech>()
    @Volatile private var lastEventId = ""
    @Volatile private var lastEventAt = 0L
    private var speechWakeLock: PowerManager.WakeLock? = null
    private var activeFocusRequest: AudioFocusRequest? = null
    @Suppress("DEPRECATION")
    private val legacyFocusListener = AudioManager.OnAudioFocusChangeListener { }

    private data class PendingSpeech(
        val appContext: Context,
        val text: String,
        val langCode: String,
        val retriedAfterDeadBinder: Boolean = false
    )

    fun isEnabled(context: Context): Boolean {
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getLanguageMode(context: Context): String {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LANG_MODE, MODE_AUTO) ?: MODE_AUTO
        return when (raw) {
            MODE_HI, MODE_EN -> raw
            else -> MODE_AUTO
        }
    }

    fun setLanguageMode(context: Context, mode: String) {
        val clean = when (mode) {
            MODE_HI, MODE_EN -> mode
            else -> MODE_AUTO
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LANG_MODE, clean).apply()
    }

    fun isTxnsExpanded(context: Context): Boolean {
        // Minimized by default per Admin spec.
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_TXNS_EXPANDED, false)
    }

    fun setTxnsExpanded(context: Context, expanded: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TXNS_EXPANDED, expanded).apply()
    }

    fun resolveLanguage(appLanguage: String, prefMode: String): String {
        return when (prefMode.lowercase(Locale.ROOT)) {
            MODE_HI -> MODE_HI
            MODE_EN -> MODE_EN
            else -> when (appLanguage.lowercase(Locale.ROOT)) {
                LocaleHelper.LANG_HI, LocaleHelper.LANG_MR -> MODE_HI
                else -> MODE_EN
            }
        }
    }

    fun resolveLanguage(context: Context): String {
        return resolveLanguage(
            appLanguage = LocaleHelper.currentLanguage(context),
            prefMode = getLanguageMode(context)
        )
    }

    fun buildAnnouncementText(resolvedLang: String, amountRs: Int, payerName: String): String {
        val cleanAmount = amountRs.coerceAtLeast(0)
        val cleanName = payerName.trim().replace(Regex("\\s+"), " ")
        return if (resolvedLang == MODE_HI) {
            if (cleanName.isNotEmpty()) {
                "फ़ोनपे पर $cleanName से $cleanAmount रुपये प्राप्त हुए"
            } else {
                "फ़ोनपे पर $cleanAmount रुपये प्राप्त हुए"
            }
        } else {
            if (cleanName.isNotEmpty()) {
                "$cleanAmount rupees received from $cleanName on PhonePe"
            } else {
                "$cleanAmount rupees received on PhonePe"
            }
        }
    }

    fun shouldPlayAudio(ringerMode: Int, audioMode: Int, soundBoxEnabled: Boolean): Boolean {
        if (!soundBoxEnabled) return false
        if (ringerMode != AudioManager.RINGER_MODE_NORMAL) return false
        return when (audioMode) {
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_RINGTONE -> false
            else -> true
        }
    }

    fun shouldVibrate(ringerMode: Int, soundBoxEnabled: Boolean): Boolean {
        if (!soundBoxEnabled) return false
        return ringerMode == AudioManager.RINGER_MODE_NORMAL ||
            ringerMode == AudioManager.RINGER_MODE_VIBRATE
    }

    fun warmUp(context: Context) {
        val appCtx = context.applicationContext
        mainHandler.post { ensureTts(appCtx) }
    }

    /**
     * Triggered automatically on non-duplicate PhonePe credits for Admin accounts.
     */
    fun onIncomingCredit(context: Context, event: PaytmCreditEvent) {
        val appCtx = context.applicationContext
        if (!PaytmNotificationParser.canReadPaytm(appCtx)) return
        if (event.amountRs <= 0) return

        val now = System.currentTimeMillis()
        if (event.id == lastEventId && (now - lastEventAt) < 5_000L) return
        lastEventId = event.id
        lastEventAt = now

        fireAlert(appCtx, event.amountRs, event.payerName)
    }

    data class LastPlayOutcome(
        val playedEvent: PaytmCreditEvent?,
        val warningHint: String?
    )

    /**
     * Plays the latest saved PhonePe payer name + amount using the exact incoming voice format
     * (falls back to a sample announcement only if no PhonePe transaction is saved yet).
     */
    fun playLastAnnouncement(context: Context): LastPlayOutcome {
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx)) {
            return LastPlayOutcome(null, "SoundBox is OFF — turn it ON to hear voice alerts")
        }
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringer = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        if (ringer == AudioManager.RINGER_MODE_SILENT) {
            return LastPlayOutcome(null, "Phone is in Silent mode — SoundBox muted")
        }
        val latest = PaytmPaymentStore.listRecent(appCtx).firstOrNull()
        if (latest != null && latest.amountRs > 0) {
            fireAlert(appCtx, latest.amountRs, latest.payerName)
            val hint = if (ringer == AudioManager.RINGER_MODE_VIBRATE) {
                "Phone is in Vibrate mode — vibrated without audio"
            } else null
            return LastPlayOutcome(latest, hint)
        }
        val lang = resolveLanguage(appCtx)
        val sampleName = if (lang == MODE_HI) "राहुल शर्मा" else "Rahul Sharma"
        fireAlert(appCtx, 299, sampleName)
        val hint = if (ringer == AudioManager.RINGER_MODE_VIBRATE) {
            "Phone is in Vibrate mode — vibrated without audio"
        } else {
            "No PhonePe txn saved yet — played sample"
        }
        return LastPlayOutcome(null, hint)
    }

    /**
     * Plays a sample Hindi/English SoundBox announcement; returns a short status hint if muted/silent.
     */
    fun testAnnouncement(context: Context): String? = playLastAnnouncement(context).warningHint

    private fun fireAlert(appCtx: Context, amountRs: Int, payerName: String) {
        val enabled = isEnabled(appCtx)
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        val audioMode = am?.mode ?: AudioManager.MODE_NORMAL

        if (shouldVibrate(ringerMode, enabled)) {
            triggerVibration(appCtx)
        }

        if (!shouldPlayAudio(ringerMode, audioMode, enabled)) return

        val resolvedLang = resolveLanguage(appCtx)
        val message = buildAnnouncementText(resolvedLang, amountRs, payerName)

        mainHandler.post {
            acquireShortWakeLock(appCtx)
            requestAudioFocus(appCtx)
            playSoundBoxChime()
            ensureTts(appCtx)
            if (ttsReady && tts != null) {
                mainHandler.postDelayed({
                    speakNow(PendingSpeech(appCtx, message, resolvedLang))
                }, 320L)
            } else {
                enqueuePending(PendingSpeech(appCtx, message, resolvedLang))
            }
        }
    }

    private fun acquireShortWakeLock(appCtx: Context) {
        runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = speechWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "RideHelper:SoundBoxAudio"
            ).apply {
                setReferenceCounted(false)
                speechWakeLock = this
            }
            lock.acquire(12_000L)
        }
    }

    private fun releaseWakeLockQuietly() {
        runCatching {
            if (speechWakeLock?.isHeld == true) speechWakeLock?.release()
        }
    }

    private fun speechAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun requestAudioFocus(appCtx: Context) {
        runCatching {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = activeFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(speechAudioAttributes())
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener { }
                    .build()
                    .also { activeFocusRequest = it }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    legacyFocusListener,
                    AudioManager.STREAM_NOTIFICATION,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
            mainHandler.removeCallbacks(focusSafetyRelease)
            mainHandler.postDelayed(focusSafetyRelease, 9_000L)
        }
    }

    private val focusSafetyRelease = Runnable {
        releaseWakeLockQuietly()
    }

    private fun abandonAudioFocus(appCtx: Context) {
        runCatching {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activeFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(legacyFocusListener)
            }
        }
        mainHandler.removeCallbacks(focusSafetyRelease)
        releaseWakeLockQuietly()
    }

    private fun enqueuePending(item: PendingSpeech) {
        if (pendingQueue.size >= 8) pendingQueue.removeFirstOrNull()
        pendingQueue.addLast(item)
    }

    private fun playSoundBoxChime() {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 88)
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 240)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 350L)
        }
    }

    private fun triggerVibration(appCtx: Context) {
        runCatching {
            val pattern = longArrayOf(0L, 120L, 70L, 190L)
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() != true) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = VibrationEffect.createWaveform(pattern, -1)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }
        }
    }

    private fun ensureTts(appCtx: Context) {
        if (tts != null || ttsInitializing) return
        ttsInitializing = true
        runCatching {
            tts = TextToSpeech(appCtx) { status ->
                mainHandler.post {
                    ttsInitializing = false
                    if (status != TextToSpeech.SUCCESS) {
                        runCatching { tts?.shutdown() }
                        tts = null
                        ttsReady = false
                        pendingQueue.clear()
                        abandonAudioFocus(appCtx)
                        return@post
                    }
                    tts?.let { engine ->
                        runCatching { engine.setAudioAttributes(speechAudioAttributes()) }
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit
                            override fun onDone(utteranceId: String?) {
                                mainHandler.post { abandonAudioFocus(appCtx) }
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                mainHandler.post { abandonAudioFocus(appCtx) }
                            }
                            override fun onError(utteranceId: String?, errorCode: Int) {
                                mainHandler.post { abandonAudioFocus(appCtx) }
                            }
                        })
                    }
                    ttsReady = true
                    while (pendingQueue.isNotEmpty()) {
                        val next = pendingQueue.removeFirstOrNull() ?: break
                        speakNow(next)
                    }
                }
            }
        }.onFailure {
            ttsInitializing = false
            tts = null
            ttsReady = false
        }
    }

    private fun speakNow(item: PendingSpeech) {
        val engine = tts
        if (engine == null || !ttsReady) {
            enqueuePending(item)
            ensureTts(item.appContext)
            return
        }
        val spokenOk = runCatching {
            val preferredLocale = if (item.langCode == MODE_HI) Locale("hi", "IN") else Locale("en", "IN")
            val primaryRes = engine.setLanguage(preferredLocale)
            val useHindiVoice = item.langCode == MODE_HI &&
                primaryRes != TextToSpeech.LANG_MISSING_DATA &&
                primaryRes != TextToSpeech.LANG_NOT_SUPPORTED
            if (!useHindiVoice) {
                val fallback = if (item.langCode == MODE_EN) Locale("en", "IN") else Locale.US
                val fbRes = engine.setLanguage(fallback)
                if (fbRes == TextToSpeech.LANG_MISSING_DATA || fbRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.setLanguage(Locale.US)
                }
            }

            val voiceLang = if (useHindiVoice) "hi" else "en"
            val bestVoice: Voice? = engine.voices
                ?.filter { v -> v.locale?.language == voiceLang }
                ?.sortedByDescending { v ->
                    val nameLow = v.name.lowercase(Locale.ROOT)
                    var score = 0
                    if (v.locale?.country == "IN") score += 4
                    if (nameLow.contains("female") && !nameLow.contains("male ")) score += 2
                    if (!v.isNetworkConnectionRequired) score += 1
                    score
                }
                ?.firstOrNull()
            if (bestVoice != null) {
                engine.voice = bestVoice
            }

            engine.setPitch(1.05f)
            engine.setSpeechRate(0.96f)
            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_NOTIFICATION)
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            engine.speak(item.text, TextToSpeech.QUEUE_ADD, params, "soundbox_${System.currentTimeMillis()}") == TextToSpeech.SUCCESS
        }.getOrDefault(false)

        if (!spokenOk) {
            // Remote TTS binder often unbinds when idle in background; rebuild once and retry.
            runCatching { engine.shutdown() }
            tts = null
            ttsReady = false
            ttsInitializing = false
            if (!item.retriedAfterDeadBinder) {
                enqueuePending(item.copy(retriedAfterDeadBinder = true))
                ensureTts(item.appContext)
            } else {
                abandonAudioFocus(item.appContext)
            }
        }
    }
}
