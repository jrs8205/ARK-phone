package org.jarsi.arkphone.telecom

import org.jarsi.arkphone.diagnostics.*
import android.app.NotificationManager
import android.media.AudioManager

/** The system owns DND filtering and the short in-call cue. In all other
 * cases the notification is only the visible surface, even on older phones. */
internal data class RingPlan(val system: Boolean, val sound: Boolean, val vibrate: Boolean)

internal fun incomingRingPlan(
    filter: Int,
    inCall: Boolean,
    mode: Int,
    ringVolume: Int,
    vibrateForCalls: Boolean,
    voiceOnly: Boolean,
    waiting: Boolean = false,
): RingPlan {
    if (filter != NotificationManager.INTERRUPTION_FILTER_ALL || inCall) {
        return RingPlan(system = true, sound = false, vibrate = false)
    }
    // A second call can arrive before Android switches audio mode. Until
    // then a sound channel could play a full ringtone instead of a short cue.
    if (waiting) return RingPlan(system = false, sound = false, vibrate = false)
    val normal = mode == AudioManager.RINGER_MODE_NORMAL
    return RingPlan(
        system = false,
        sound = normal && ringVolume > 0 && !voiceOnly,
        vibrate = mode == AudioManager.RINGER_MODE_VIBRATE || (normal && vibrateForCalls),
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
