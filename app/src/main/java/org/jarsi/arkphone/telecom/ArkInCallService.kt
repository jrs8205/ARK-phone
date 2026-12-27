package org.jarsi.arkphone.telecom

import android.app.KeyguardManager
import android.os.PowerManager
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.data.model.AnnounceMode
import org.jarsi.arkphone.data.model.BlockedCallAction
import org.jarsi.arkphone.data.model.Settings
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.ui.incall.InCallActivity
import javax.inject.Inject

@AndroidEntryPoint
class ArkInCallService : InCallService() {

    @Inject lateinit var ringSilencer: RingSilencer
    @Inject lateinit var carrierRingAlerts: CarrierRingAlerts
    @Inject lateinit var callController: CallController
    @Inject lateinit var callNotifications: CallNotifications
    // Created with the service so the proximity lock tracks every call.
    @Inject lateinit var proximityController: ProximityController
    @Inject lateinit var callerAnnouncer: CallerAnnouncer
    @Inject lateinit var settingsCache: SettingsCache
    @Inject lateinit var ruleEvaluator: CallRuleEvaluator
    @Inject lateinit var rejectedCallReclassifier: RejectedCallReclassifier
    @Inject lateinit var blockedCallNotifier: BlockedCallNotifier
    @Inject @ApplicationScope lateinit var appScope: CoroutineScope

    private val handlesByCall = mutableMapOf<Call, TelecomCallHandle>()
    private val callbacksByCall = mutableMapOf<Call, Call.Callback>()
    private val lastStatus = mutableMapOf<String, CallStatus>()

    /** Calls a voicemail-mode block let ring out silently: the log row they
     *  leave behind is rewritten to blocked once the call disappears. */
    private val silentlyBlocked = mutableMapOf<String, Pair<String, Long>>()

    override fun onCreate() {
        if (DIAG) record(E.service_incall_created)
        super.onCreate()
        callController.attachAudioController(
            AudioControllerOwner.CARRIER,
            object : InCallAudioController {
                override fun applyMuted(muted: Boolean) = setMuted(muted)
                override fun applyRoute(speaker: Boolean) = setAudioRoute(
                    if (speaker) {
                        CallAudioState.ROUTE_SPEAKER
                    } else {
                        CallAudioState.ROUTE_WIRED_OR_EARPIECE
                    },
                )
            },
        )
    }

    override fun onDestroy() {
        if (DIAG) record(E.service_incall_destroyed)
        callbacksByCall.forEach { (call, callback) -> call.unregisterCallback(callback) }
        callbacksByCall.clear()
        handlesByCall.values.forEach {
            if (DIAG) record(E.carrier_teardown) { localId(it.id) }
            carrierRingAlerts.end(it.id)
            // A service teardown may be the only removal callback we get.
            callController.onCallRemoved(it.id)
            callNotifications.callEnded(it.id, callController.calls.value)
        }
        handlesByCall.clear()
        callController.detachAudioController(AudioControllerOwner.CARRIER)
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        callNotifications.ensureChannels()
        val handle = TelecomCallHandle(call)
        if (DIAG) record(E.carrier_added) {
            localId(handle.id)
            carrier(call.details)
            num(K.state, handle.telecomState)
        }
        handlesByCall[call] = handle
        val callback = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) {
                if (DIAG) record(E.carrier_state) {
                    localId(handle.id)
                    num(K.state, state)
                    carrier(call.details)
                }
                if (handlesByCall[call] === handle) publishUpdate(handle)
            }
            override fun onDetailsChanged(call: Call, details: Call.Details) {
                if (DIAG) record(E.carrier_details) {
                    localId(handle.id)
                    carrier(details)
                }
                callController.onCallChanged()
            }
        }
        call.registerCallback(callback)
        callbacksByCall[call] = callback
        callController.onCallAdded(handle)
        publishUpdate(handle)
    }

    override fun onCallRemoved(call: Call) {
        callbacksByCall.remove(call)?.let(call::unregisterCallback)
        handlesByCall.remove(call)?.let { handle ->
            if (DIAG) record(E.carrier_removed) {
                localId(handle.id)
                carrier(call.details)
            }
            carrierRingAlerts.end(handle.id)
            lastStatus.remove(handle.id)
            callerAnnouncer.onRingingStopped(handle.id)
            callController.onCallRemoved(handle.id)
            callNotifications.callEnded(handle.id, callController.calls.value)
            silentlyBlocked.remove(handle.id)?.let { (number, notBefore) ->
                appScope.launch { rejectedCallReclassifier.markBlocked(number, notBefore) }
            }
        }
    }

    override fun onSilenceRinger() {
        val ringing = callController.calls.value.filter { it.status == CallStatus.RINGING && !it.viaArkCall }
        if (DIAG) record(E.ring_silence_telecom) { num(K.count, ringing.size) }
        Log.i(TAG, "Ring silence source=telecom")
        ringing.forEach(ringSilencer::silenceRinging)
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        if (DIAG) record(E.audio_carrier) {
            flag(K.muted, audioState.isMuted)
            num(K.route, audioState.route)
            num(K.routes, audioState.supportedRouteMask)
        }
        callController.onAudioStateChanged(
            muted = audioState.isMuted,
            speakerOn = audioState.route == CallAudioState.ROUTE_SPEAKER,
            earpiece = audioState.route == CallAudioState.ROUTE_EARPIECE,
        )
        callController.carrierRoutes(audioState.route, audioState.supportedRouteMask)
    }

    private fun publishUpdate(handle: TelecomCallHandle) {
        callController.onCallChanged()
        val status = mapTelecomState(handle.telecomState)
        if (lastStatus[handle.id] == status) return
        val previous = lastStatus[handle.id]
        lastStatus[handle.id] = status
        val info = callController.calls.value.firstOrNull { it.id == handle.id } ?: return
        if (status != CallStatus.RINGING) {
            carrierRingAlerts.end(info.id)
            callerAnnouncer.onRingingStopped(info.id)
        }
        when (status) {
            CallStatus.RINGING -> handleRinging(info)
            CallStatus.DIALING, CallStatus.ACTIVE -> {
                callNotifications.showOngoingCall(info)
                if (previous == null || previous == CallStatus.RINGING) {
                    startActivity(InCallActivity.intent(this))
                }
            }
            CallStatus.DISCONNECTED -> callNotifications.callEnded(info.id, callController.calls.value)
            else -> Unit
        }
    }

    /**
     * The whole ringing path waits for the persisted settings: on a cold
     * start (telecom spawns the process for the incoming call) they have not
     * loaded by the time the call rings — a synchronous read is always the
     * default then. Rule evaluation comes first because Android never feeds
     * saved contacts to the screening service; a rule-blocked call is
     * rejected here before any ringtone, announcement or UI.
     */
    private fun handleRinging(info: CallInfo) {
        // The log row is dated at ring start, which is already in the past
        // here — pad the match window backwards to cover clock differences.
        val ringNotBeforeMillis = System.currentTimeMillis() - RING_START_MARGIN_MILLIS
        val ring = carrierRingAlerts.begin(info.id)
        appScope.launch {
            val decision = ruleEvaluator.evaluate(info.number, info.simAccountId)
            if (DIAG) record(E.carrier_rules) {
                localId(info.id)
                flag(K.blocked, decision.block)
                choice(K.action, settingsCache.current.blockedCallAction)
            }
            val stillRinging = callController.calls.value
                .firstOrNull { it.id == info.id }?.status == CallStatus.RINGING
            if (!stillRinging || carrierRingAlerts.current(info.id) !== ring) return@launch
            if (decision.block) {
                val action = settingsCache.current.blockedCallAction
                Log.i(TAG, "In-call rule block: action=$action ${decision.details}")
                blockedCallNotifier.onCallBlocked(info.number)
                if (action == BlockedCallAction.VOICEMAIL) {
                    // Silent pass-through: nothing rings or shows here while
                    // the caller hears normal ringing and lands in voicemail.
                    silentlyBlocked[info.id] = info.number.orEmpty() to ringNotBeforeMillis
                } else {
                    callController.reject(info.id)
                    rejectedCallReclassifier.markBlocked(info.number.orEmpty(), ringNotBeforeMillis)
                }
                return@launch
            }
            ring.admitted = true
            if (ring.silenced) {
                ringSilencer.silenceRinging(info)
                return@launch
            }
            val settings = settingsCache.current
            if (DIAG) record(E.carrier_ring) {
                localId(info.id)
                choice(K.announce, settings.announceMode)
            }
            Log.i(
                TAG,
                "Ring channel decision: mode=${settings.announceMode} rule=${decision.details}",
            )
            callerAnnouncer.onRinging(info)
            callNotifications.showIncomingCall(
                info,
                silentRing = settings.announceMode == AnnounceMode.VOICE_ONLY,
                waiting = callController.calls.value.any { it.status.isOffHook },
            )
            if (shouldLaunchIncomingUiDirectly()) {
                startActivity(InCallActivity.intent(this@ArkInCallService))
            }
        }
    }

    private companion object {
        const val TAG = "ArkPhone"
        const val SETTINGS_WAIT_TIMEOUT_MILLIS = 500L
        const val RING_START_MARGIN_MILLIS = 10_000L
    }

    /**
     * System-bound InCallServices are exempt from background-start limits, and
     * the singleTask/singleTop launch mode absorbs the duplicate start when the
     * full-screen intent fires too.
     */
    private fun shouldLaunchIncomingUiDirectly(): Boolean {
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive != false
        val keyguardShowing = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        return shouldOpenIncomingCallScreen(
            interactive = interactive,
            keyguardShowing = keyguardShowing,
            fullScreenIntentAllowed = canUseFullScreenIntentCompat(),
            incomingNotificationsUsable = callNotifications.incomingNotificationsUsable(),
        )
    }

    private fun canUseFullScreenIntentCompat(): Boolean = callNotifications.canUseFullScreenIntent()
}
