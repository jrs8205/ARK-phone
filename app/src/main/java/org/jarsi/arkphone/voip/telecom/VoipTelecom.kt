package org.jarsi.arkphone.voip.telecom

import org.jarsi.arkphone.telecom.SpeakerRoutes
import org.jarsi.arkphone.telecom.InCallAudioController

/**
 * Platform registration for a self-managed call: audio focus, Bluetooth and
 * speaker routing, volume keys and coexistence with carrier calls all come
 * from Telecom once the call is added.
 */
interface VoipTelecom {
    /**
     * False when the platform refuses the call outright — the caller must not
     * proceed. Registration is asynchronous under the hood, so a later refusal
     * arrives through [onFailed] instead of the return value. [onReady] marks
     * the start of Telecom's CallStyle watch. [onSystemAnswer] suspends until
     * recording is permitted or the attempt has failed.
     */
    fun add(
        handle: VoipCallHandle,
        onReady: () -> Unit,
        onSystemAnswer: suspend () -> Boolean,
        onSystemDisconnect: () -> Unit,
        onRoutes: (SpeakerRoutes) -> Unit,
        onFailed: () -> Unit,
    ): Boolean

    /** The user answered in ARK's own UI; the platform must hear it too. */
    fun answered(id: String)

    fun setActive(id: String)

    /** Routes audio to the speaker or back to the earpiece via Telecom. */
    fun requestSpeaker(id: String, speakerOn: Boolean)

    /** Never saved for replay, including when a route disappears. */
    fun requestAutomaticSpeaker(id: String)

    /**
     * Detach the call immediately. If registration is in flight, disconnect its
     * late control without notifying the removed call. The next registration
     * waits for teardown so Telecom does not reject a concurrent ringing call.
     * [onReleased] runs once after disconnect, refusal or bounded cleanup timeout,
     * or immediately for a stale id. Carrier fallback waits for this callback.
     * A timeout releases the local wait without confirming platform teardown.
     */
    fun remove(id: String, onReleased: () -> Unit = {})
}

/** What the coordinator needs from ARK's existing call surfaces. */
interface VoipCallUi {
    fun added(handle: VoipCallHandle)
    fun changed()
    fun nameChanged(handle: VoipCallHandle) = changed()
    fun removed(id: String)
    fun showOngoing(handle: VoipCallHandle)

    /** Kills the insistent ringtone the moment the call is answered. */
    fun silenceRinging(handle: VoipCallHandle)
    fun clearNotification()
    fun openCallScreen()
    /** A successful request alone does not grant recording. Complete only after promotion. */
    fun startCallService(handle: VoipCallHandle, microphone: Boolean, result: (Boolean) -> Unit)
    fun stopCallService()

    /** Mounts this call's mute/speaker handler behind the in-call buttons. */
    fun attachAudioControls(controller: InCallAudioController)
    fun detachAudioControls()
    fun routesChanged(id: String, routes: SpeakerRoutes)
    fun audioStateChanged(muted: Boolean, speakerOn: Boolean, earpiece: Boolean = !speakerOn)
}
