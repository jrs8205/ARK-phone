package org.jarsi.arkphone.voip.telecom

import android.app.Notification
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.telecom.AudioControllerOwner
import org.jarsi.arkphone.telecom.CallController
import org.jarsi.arkphone.telecom.CallNotifications
import org.jarsi.arkphone.telecom.CallStatus
import org.jarsi.arkphone.telecom.CallerAnnouncer
import org.jarsi.arkphone.telecom.RingSilencer
import org.jarsi.arkphone.telecom.RingingScreenOff
import org.jarsi.arkphone.telecom.SpeakerRoutes
import org.jarsi.arkphone.telecom.isOffHook
import org.jarsi.arkphone.ui.incall.InCallActivity
import org.jarsi.arkphone.voip.CallServiceGate
import org.jarsi.arkphone.voip.VoipForegroundService

/** ARK and carrier calls share the controller, notification ID and call screen.
 *  The ARK service owns its CallStyle row throughout ringing and conversation. */
@Singleton
class CallControllerVoipCallUi @Inject constructor(
    @ApplicationContext private val context: Context,
    private val callController: CallController,
    private val callNotifications: CallNotifications,
    private val callerAnnouncer: CallerAnnouncer,
    private val settingsCache: SettingsCache,
    private val ringSilencer: RingSilencer,
    private val screenOff: RingingScreenOff,
) : VoipCallUi {

    override fun added(handle: VoipCallHandle) {
        callNotifications.ensureChannels()
        callController.onCallAdded(handle)
    }

    override fun changed() {
        callController.onCallChanged()
        for (call in callController.calls.value) {
            if (call.viaArkCall && call.status != CallStatus.RINGING) screenOff.stop(call.id)
        }
    }

    override fun removed(id: String) {
        // An ARK ring that ends unanswered must also stop mid-announcement.
        screenOff.stop(id)
        callerAnnouncer.onRingingStopped(id)
        callController.onCallRemoved(id)
    }

    override fun nameChanged(handle: VoipCallHandle) {
        callController.onCallChanged()
        callController.calls.value.firstOrNull { it.id == handle.id }?.let(callNotifications::updateArkName)
    }

    internal fun showIncoming(handle: VoipCallHandle, post: ((Notification) -> Unit)? = null) {
        if (DIAG) record(E.call_show_incoming) {
            localId(handle.id)
            flag(K.foreground, post != null)
        }
        val info = callController.calls.value.first { it.id == handle.id && it.status == CallStatus.RINGING }
        screenOff.watch(info.id) {
            val ringing = callController.calls.value.firstOrNull { it.id == info.id && it.status == CallStatus.RINGING }
            if (ringing != null) ringSilencer.silenceRinging(ringing)
        }
        val settings = settingsCache.current
        val plan = callNotifications.showIncomingCall(
            info,
            announceMode = settings.announceMode,
            waiting = callController.calls.value.any { it.status.isOffHook },
            // With the app in the background, openCallScreen is a blocked
            // background launch — the heads-up banner is then the only
            // answer surface and must not be suppressed.
            arkBanner = !appInForeground(),
            post = post,
        ) ?: return
        callerAnnouncer.onRinging(info, plan, settings.announceIntervalSeconds)
    }

    private fun appInForeground(): Boolean {
        val state = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(state)
        return state.importance <=
            android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    override fun showOngoing(handle: VoipCallHandle) {
        if (DIAG) record(E.call_show_ongoing) { localId(handle.id) }
        callController.calls.value.firstOrNull { it.id == handle.id }
            ?.let(callNotifications::showOngoingCall)
    }

    override fun silenceRinging(handle: VoipCallHandle) {
        if (DIAG) record(E.call_answer_silence) { localId(handle.id) }
        callController.answering(handle.id)
        // This path is an answer. Unlike a power-key silence it retires both actions.
        screenOff.stop(handle.id)
        callerAnnouncer.onRingingStopped(handle.id)
        callNotifications.stopRinging(handle.id)
    }

    override fun clearNotification() {
        val calls = callController.calls.value
        if (calls.isEmpty()) return callNotifications.clear()
        val ark = calls.firstOrNull { it.viaArkCall } ?: return
        callNotifications.callEnded(ark.id, calls)
    }

    override fun openCallScreen() {
        context.startActivity(InCallActivity.intent(context))
    }

    private val gate = CallServiceGate()
    private var serviceHandle: VoipCallHandle? = null
    private var directAnswer: (() -> Unit)? = null

    override fun startCallService(handle: VoipCallHandle, microphone: Boolean, result: (Boolean) -> Unit) {
        serviceHandle = handle
        gate.request(handle.id, microphone, {
            val direct = directAnswer
            if (DIAG) record(E.service_launch) {
                localId(handle.id)
                flag(K.direct, direct != null)
                flag(K.microphone, microphone)
            }
            if (microphone && direct != null) direct()
            else try {
                VoipForegroundService.start(context, handle.id, microphone)
            } catch (e: RuntimeException) {
                if (DIAG) record(E.service_failure) { failure(e) }
                android.util.Log.w("ArkPhone", "ARK service launch refused microphone=$microphone", e)
                throw e
            }
        }, result)
    }

    /** The system delivered the notification action to this very service.
     * Upgrade here, without losing the sender's privilege to another start. */
    internal fun serviceCommand(id: String?, action: String?, promote: (Boolean, Notification) -> Unit): Boolean {
        if (DIAG) record(E.service_match) {
            localId(id)
            flag(K.current, serviceHandle != null && id == serviceHandle?.id)
            flag(K.direct, action == CallNotifications.ACTION_ANSWER)
        }
        val handle = serviceHandle ?: return false
        if (id != handle.id) return gate.needed
        fun deliver(microphone: Boolean) = gate.deliver(id, microphone) {
            try {
                if (microphone) {
                    val info = callController.calls.value.first { it.id == id && it.viaArkCall }
                    promote(true, callNotifications.buildOngoingCall(info.copy(status = CallStatus.DIALING)))
                    callNotifications.ongoingPromoted(id)
                } else {
                    showIncoming(handle) { promote(false, it) }
                }
            } catch (e: RuntimeException) {
                if (DIAG) record(E.service_failure) { failure(e) }
                android.util.Log.w("ArkPhone", "ARK promotion refused microphone=$microphone", e)
                throw e
            }
        }
        when (action) {
            CallNotifications.ACTION_ANSWER -> {
                directAnswer = { deliver(true) }
                try {
                    callController.answer(handle.id)
                } finally {
                    directAnswer = null
                }
            }
            VoipForegroundService.RING -> deliver(false)
            VoipForegroundService.MEDIA -> deliver(true)
        }
        return gate.needed
    }

    override fun stopCallService() {
        gate.stop()
        serviceHandle = null
        VoipForegroundService.stop(context)
    }

    // The carrier path's controller is set by ArkInCallService, which never
    // binds for a self-managed ARK call — without this the mute and speaker
    // buttons act on null or on a stale carrier controller. Detaching by
    // owner hands the surface back to a still-active carrier call.
    override fun attachAudioControls(controller: org.jarsi.arkphone.telecom.InCallAudioController) {
        callController.attachAudioController(AudioControllerOwner.ARK, controller)
        callController.onAudioStateChanged(muted = false, speakerOn = false, earpiece = true)
    }

    override fun detachAudioControls() {
        callController.detachAudioController(AudioControllerOwner.ARK)
    }

    override fun routesChanged(id: String, routes: SpeakerRoutes) = callController.arkRoutes(id, routes)

    override fun audioStateChanged(muted: Boolean, speakerOn: Boolean, earpiece: Boolean) {
        // Off speaker, an ARK call plays through the earpiece — and the
        // earpiece flag is what arms the proximity screen-off. Left false, the
        // screen stayed lit against the ear (field-hit 2026-08-09 17:27).
        callController.onAudioStateChanged(
            muted = muted,
            speakerOn = speakerOn,
            earpiece = earpiece,
        )
    }
}
