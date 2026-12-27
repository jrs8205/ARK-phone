package org.jarsi.arkphone.telecom

import org.jarsi.arkphone.diagnostics.*
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun AudioManager.inConversation() =
    mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION

@Suppress("DEPRECATION")
internal fun Context.vibrateForCalls(): Boolean {
    // From Android 13 the vibrator service applies the user's ring intensity
    // and master switch to USAGE_RINGTONE. The old setting may be out of sync.
    return Build.VERSION.SDK_INT >= 33 ||
        Settings.System.getInt(contentResolver, Settings.System.VIBRATE_WHEN_RINGING, 0) != 0
}

internal class AndroidRingOutput(
    private val context: Context,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : RingOutput {
    private val audio = context.getSystemService(AudioManager::class.java)
    @Suppress("DEPRECATION")
    private val vibrator = context.getSystemService(Vibrator::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .apply {
            // One vibration owner, including ringtones containing haptic tracks.
            if (Build.VERSION.SDK_INT >= 29) setHapticChannelsMuted(true)
        }
        .build()

    override fun canPlay() = audio.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
        audio.getStreamVolume(AudioManager.STREAM_RING) > 0 && !audio.inConversation()

    @Suppress("DEPRECATION")
    override fun vibrate() {
        if (DIAG) record(E.ring_vibrate)
        runCatching {
            val effect = VibrationEffect.createWaveform(longArrayOf(0, 1000, 1000), 0)
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(effect, VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_RINGTONE).build())
            } else {
                vibrator.vibrate(effect, attributes)
            }
        }.onFailure {
            if (DIAG) record(E.ring_vibrate_failed) { failure(it) }
            Log.w(TAG, "Cannot start ring vibration", it)
        }
    }

    override fun stopVibrating() {
        if (DIAG) record(E.ring_vibrate_stop)
        runCatching { vibrator.cancel() }.onFailure {
            if (DIAG) record(E.ring_stop_failed) { failure(it) }
            Log.w(TAG, "Cannot stop ring vibration", it)
        }
    }

    override fun prepare(onReady: (RingTone) -> Unit) {
        if (DIAG) record(E.ring_prepare)
        scope.launch {
            val tone = withContext(io) {
                runCatching { load() }.onFailure {
                    if (DIAG) record(E.ring_prepare_failed) { failure(it) }
                    Log.w(TAG, "Cannot prepare ringtone", it)
                }.getOrNull()
            }
            if (DIAG) record(E.ring_prepared) { flag(K.ready, tone != null) }
            if (tone != null) onReady(tone)
        }
    }

    private fun load(): RingTone? {
        // Respect "None". Pass the symbolic URI so MediaPlayer can use the
        // system's cached copy even when the actual provider is inaccessible.
        val type = RingtoneManager.TYPE_RINGTONE
        if (RingtoneManager.getActualDefaultRingtoneUri(context, type) == null) return null
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(attributes)
            player.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            player.setDataSource(context, RingtoneManager.getDefaultUri(type))
            player.isLooping = true
            player.prepare()
            return PreparedTone(player)
        } catch (e: Exception) {
            player.release()
            throw e
        }
    }

    private inner class PreparedTone(private val player: MediaPlayer) : RingTone {
        // A distinct focus client keeps the speech engine's duck request
        // independent. Telecom can already hold exclusive call focus, or the
        // OS can deny background focus. Neither should swallow a real call.
        private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { }
            .build()
        private var focused = false
        private var released = false

        override fun play() {
            player.setOnErrorListener { _, what, extra ->
                if (DIAG) record(E.ring_error) {
                    num(K.code, what)
                    num(K.extra, extra)
                }
                Log.w(TAG, "Incoming ringtone failed ($what, $extra)")
                release()
                true
            }
            focused = runCatching {
                audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }.getOrDefault(false)
            Log.i(TAG, "Starting incoming ringtone, focus=$focused")
            if (DIAG) record(E.ring_start) { flag(K.focused, focused) }
            player.start()
        }

        override fun release() {
            if (DIAG) record(E.ring_released)
            if (released) return
            released = true
            runCatching { player.release() }.onFailure {
                if (DIAG) record(E.ring_release_failed) { failure(it) }
                Log.w(TAG, "Cannot release ringtone", it)
            }
            if (focused) {
                focused = false
                runCatching { audio.abandonAudioFocusRequest(focus) }
                    .onFailure { Log.w(TAG, "Cannot release ring focus", it) }
            }
        }
    }

    private companion object {
        const val TAG = "ArkPhone"
    }
}
