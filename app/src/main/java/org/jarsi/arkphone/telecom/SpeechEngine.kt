package org.jarsi.arkphone.telecom

import org.jarsi.arkphone.diagnostics.*
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.os.ConfigurationCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

interface SpeechEngine {
    fun speak(text: String)
    fun stop()
}

/**
 * The voice the announcement should use: the language the app itself speaks,
 * when the engine actually has it. Null leaves the engine's own default in
 * place — which is what the app relied on until a device whose Google TTS
 * lacked the Finnish voice read Finnish names in another language, turning
 * the announcement into something the user could not make out.
 */
internal fun announcementLocale(
    appLocale: Locale,
    availability: (Locale) -> Int,
): Locale? = appLocale.takeIf { availability(it) >= TextToSpeech.LANG_AVAILABLE }

internal object AnnouncementSpeech {
    const val MIN_RATE = 0.8f
    const val MAX_RATE = 1.4f
}

/**
 * The speed to announce a caller at. The device's own text-to-speech speed
 * is followed, but only so far: a phone found in the field read its
 * announcements at 3.57x, where a name is no longer recognizable. A caller's
 * name is two seconds of speech that has to land the first time.
 */
internal fun announcementSpeechRate(systemRate: Float): Float = when {
    systemRate <= 0f -> 1f
    else -> systemRate.coerceIn(AnnouncementSpeech.MIN_RATE, AnnouncementSpeech.MAX_RATE)
}

/**
 * Lazily initialized system TTS. The engine initializes asynchronously, so the
 * first requested utterance is parked in [pending] and spoken from onInit; a
 * stop() in between drops it. All calls arrive on the main dispatcher, which
 * onInit also posts to, so the mutable state needs no synchronization.
 */
@Singleton
class TtsSpeechEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) : SpeechEngine {

    private companion object {
        const val UTTERANCE_ID = "caller_announcement"
    }

    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null
    private var focusRequest: AudioFocusRequest? = null
    private var rebuildAllowed = true
    private var initFailed = false

    override fun speak(text: String) {
        rebuildAllowed = true
        speakInternal(text)
    }

    private fun speakInternal(text: String) {
        val engine = tts ?: create() ?: return
        takeAudioFocus()
        if (!ready) {
            pending = text
            return
        }
        // Re-read every time: the engine outlives the process's first call,
        // so a speed changed in system settings meanwhile would otherwise
        // not reach the announcement until the process restarted.
        engine.setSpeechRate(currentSpeechRate())
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
        if (DIAG) record(E.speech_result) { num(K.code, result) }
        if (result != TextToSpeech.SUCCESS && rebuildAllowed) {
            // The engine also outlives the TTS package it is bound to: an
            // engine update beneath this process kills the binding for good,
            // and every speak() after that fails silently — a phone in the
            // field spoke no announcements for days. Rebuild once per
            // announcement and let onInit retry the parked text.
            rebuildAllowed = false
            Log.w("ArkPhone", "Announcement speak failed, rebuilding the TTS engine")
            runCatching { engine.shutdown() }
            tts = null
            ready = false
            pending = text
            create()
        }
    }

    override fun stop() {
        if (DIAG) record(E.speech_stop) { flag(K.ready, ready) }
        pending = null
        if (ready) tts?.stop()
        releaseAudioFocus()
    }

    /**
     * Ducks whatever else is playing for as long as the announcements run.
     * A WhatsApp call rings from WhatsApp's own player on the same stream —
     * and its ringtone cannot be silenced from here — so without ducking the
     * two mix into something the caller's name is unrecognizable in.
     */
    private fun takeAudioFocus() {
        if (focusRequest != null) return
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(announcementAudioAttributes)
            .build()
        if (audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusRequest = request
        }
    }

    private fun releaseAudioFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        context.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(request)
    }

    private val announcementAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun create(): TextToSpeech? = runCatching {
        initFailed = false
        val engine = TextToSpeech(context, ::onInit)
        if (DIAG) observeSpeech(engine)
        // When no engine can bind at all — the TTS package is mid-update —
        // the framework reports the failure synchronously from inside the
        // constructor. Keeping that object would park every later utterance
        // against an engine that never becomes ready.
        if (initFailed) {
            runCatching { engine.shutdown() }
            null
        } else {
            engine.setAudioAttributes(announcementAudioAttributes)
            tts = engine
            engine
        }
    }.getOrNull()

    private fun onInit(status: Int) {
        if (DIAG) record(E.speech_init) { num(K.code, status) }
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            applyLanguage()
            val parked = pending
            pending = null
            parked?.let { speakInternal(it) }
        } else {
            initFailed = true
            tts = null
            pending = null
        }
    }

    private fun applyLanguage() {
        val engine = tts ?: return
        val appLocale = ConfigurationCompat.getLocales(context.resources.configuration)[0]
            ?: Locale.getDefault()
        val locale = announcementLocale(appLocale) { engine.isLanguageAvailable(it) }
        if (locale != null) engine.language = locale
        Log.i(
            "ArkPhone",
            "Announcement voice: app=$appLocale applied=${locale ?: "engine default"}" +
                " voice=${runCatching { engine.voice?.locale }.getOrNull()}" +
                " rate=${currentSpeechRate()}",
        )
    }

    private fun currentSpeechRate(): Float {
        val systemRate = runCatching {
            Settings.Secure.getInt(context.contentResolver, "tts_default_rate", 100) / 100f
        }.getOrDefault(1f)
        return announcementSpeechRate(systemRate)
    }
}
