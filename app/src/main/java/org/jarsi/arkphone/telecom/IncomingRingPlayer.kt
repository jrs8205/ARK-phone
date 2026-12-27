package org.jarsi.arkphone.telecom

import android.app.NotificationManager
import android.media.AudioManager
import org.jarsi.arkphone.data.model.AnnounceMode
import org.jarsi.arkphone.diagnostics.*

/** Android filters SYSTEM rings and substitutes the short IN_CALL cue.
 * WAITING covers the gap before call audio is active. Only APP owns a player. */
internal enum class RingPath { APP, SYSTEM, IN_CALL, WAITING }

internal data class RingPlan(
    val path: RingPath,
    private val canPlayTone: Boolean,
    val vibrate: Boolean,
    val announceMode: AnnounceMode = AnnounceMode.OFF,
    val willSpeak: Boolean = false,
) {
    val system get() = path == RingPath.SYSTEM || path == RingPath.IN_CALL
    val silentRing get() = willSpeak && announceMode == AnnounceMode.VOICE_ONLY
    val sound get() = canPlayTone && !silentRing
}

internal fun incomingRingPlan(
    filter: Int,
    inCall: Boolean,
    mode: Int,
    ringVolume: Int,
    vibrateForCalls: Boolean,
    announceMode: AnnounceMode,
    waiting: Boolean = false,
): RingPlan {
    val path = when {
        inCall -> RingPath.IN_CALL
        // A sounding channel could play a full ringtone before the audio mode switches.
        waiting -> RingPath.WAITING
        filter != NotificationManager.INTERRUPTION_FILTER_ALL -> RingPath.SYSTEM
        else -> RingPath.APP
    }
    val normal = mode == AudioManager.RINGER_MODE_NORMAL
    val speak = announceMode != AnnounceMode.OFF && canAnnounce(mode, filter)
    return RingPlan(
        path = path,
        canPlayTone = path == RingPath.APP && normal && ringVolume > 0,
        vibrate = path == RingPath.APP && (mode == AudioManager.RINGER_MODE_VIBRATE || (normal && vibrateForCalls)),
        announceMode = announceMode,
        willSpeak = speak,
    )
}

internal interface RingTone {
    fun play()
    fun release()
}

internal interface RingOutput {
    fun vibrate()
    fun stopVibrating()
    fun canPlay(): Boolean
    fun prepare(onReady: (RingTone) -> Unit)
}

/**
 * Main-thread owner of the single audible ring. Preparing a content URI can
 * outlive the call. Only this object can start the prepared player, and only
 * for the very same interval, even if a held call rings again with the same id.
 */
internal class IncomingRingPlayer(private val output: RingOutput) {
    private class Ring(val id: String, val vibrating: Boolean) {
        var tone: RingTone? = null
    }

    private var current: Ring? = null

    fun start(id: String, plan: RingPlan) {
        if (DIAG) record(E.ring_request) {
            localId(id)
            flag(K.system, plan.system)
            flag(K.sound, plan.sound)
            flag(K.vibrate, plan.vibrate)
        }
        stop()
        if (plan.system || (!plan.sound && !plan.vibrate)) return
        val ring = Ring(id, plan.vibrate)
        current = ring
        if (plan.vibrate) output.vibrate()
        if (plan.sound) output.prepare { tone ->
            if (current !== ring || !output.canPlay()) {
                if (DIAG) record(E.ring_discard) {
                    localId(id)
                    flag(K.current, current === ring)
                }
                tone.release()
            } else {
                ring.tone = tone
                try {
                    tone.play()
                    if (DIAG) record(E.ring_play) { localId(id) }
                } catch (_: RuntimeException) {
                    if (DIAG) record(E.ring_play_failed) { localId(id) }
                    ring.tone = null
                    tone.release()
                }
            }
        }
    }

    fun stop(id: String) {
        if (current?.id == id) stop()
    }

    fun stop() {
        val ring = current ?: return
        if (DIAG) record(E.ring_release) {
            localId(ring.id)
            flag(K.vibrate, ring.vibrating)
            flag(K.sound, ring.tone != null)
        }
        current = null
        if (ring.vibrating) output.stopVibrating()
        ring.tone?.release()
    }
}
