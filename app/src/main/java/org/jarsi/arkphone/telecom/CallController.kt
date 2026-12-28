package org.jarsi.arkphone.telecom

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.ui.incall.InCallActivity

private const val DTMF_TONE_MILLIS = 150L

/** Who supplied the audio surface: the system-bound in-call service for
 *  carrier calls, or the self-managed ARK call path. */
enum class AudioControllerOwner { CARRIER, ARK }

@Singleton
class CallController internal constructor(
    private val speakerEnabled: () -> Boolean = { false },
    private val emergencyNumbers: EmergencyNumbers = EmergencyNumbers { true },
    private val stopRinging: (String) -> Unit = {},
    private val removeCallTask: () -> Unit = {},
) {

    @Inject constructor(
        @ApplicationContext context: Context,
        settings: SettingsCache,
        emergencyNumbers: EmergencyNumbers,
        alerts: CarrierRingAlerts,
        notifications: CallNotifications,
        announcer: CallerAnnouncer,
    ) : this(
        { settings.ready && settings.current.answerOnSpeaker },
        emergencyNumbers,
        { id ->
            // Invalidate pending admission too. Telecom may still report
            // RINGING for a while after a local answer or reject.
            alerts.retire(id)
            notifications.stopRinging(id)
            announcer.onRingingStopped(id)
        },
        { InCallActivity.removeTask(context) },
    )

    // Only an observed incoming ring can arm this. Consume the opportunity
    // before issuing a request, including a request that fails synchronously.
    private val awaitingSpeaker = mutableSetOf<String>()
    private val routes = mutableMapOf<AudioControllerOwner, SpeakerRoutes>()

    @Synchronized
    fun carrierRoutes(route: Int, supported: Int) {
        routes[AudioControllerOwner.CARRIER] = SpeakerRoutes.carrier(route, supported)
        considerSpeaker()
    }

    @Synchronized
    fun arkRoutes(id: String, snapshot: SpeakerRoutes) {
        if (handles[id]?.viaArkCall != true) return
        routes[AudioControllerOwner.ARK] = snapshot
        considerSpeaker()
    }

    @Synchronized
    fun answering(id: String) {
        if (otherCallInProgress(id)) awaitingSpeaker.remove(id)
    }

    private fun otherCallInProgress(id: String) =
        handles.values.any { it.id != id && mapTelecomState(it.telecomState).isOffHook }

    private fun considerSpeaker() {
        for (id in awaitingSpeaker.toList()) {
            val handle = handles[id] ?: continue
            val status = mapTelecomState(handle.telecomState)
            if (status == CallStatus.RINGING) continue
            if (status == CallStatus.DIALING && handle.viaArkCall && !otherCallInProgress(id)) continue
            val owner = if (handle.viaArkCall) AudioControllerOwner.ARK else AudioControllerOwner.CARRIER
            val eligible = status == CallStatus.ACTIVE && speakerEnabled() && !otherCallInProgress(id)
            val snapshot = routes[owner]
            if (eligible && snapshot == null) continue
            awaitingSpeaker.remove(id)
            if (!eligible || snapshot?.canSwitch != true || handle.emergencyCall) continue
            val number = handle.number
            if (!number.isNullOrBlank() && emergencyNumbers.isEmergency(number)) continue
            audioControllers[owner]?.let { runCatching { it.requestAutomaticSpeaker() } }
        }
    }

    // The foreground screen owns its closing grace. If it leaves during
    // that grace, or Telecom removes the call with no screen alive, retire
    // the task from here while still serialized with the next call's arrival.
    private var removeTaskWhenHidden = false

    private val handles = LinkedHashMap<String, CallHandle>()

    private val dtmfExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "dtmf-stop").apply { isDaemon = true }
    }

    internal var scheduleDtmfStop: (Runnable) -> Future<*> = { action ->
        dtmfExecutor.schedule(action, DTMF_TONE_MILLIS, TimeUnit.MILLISECONDS)
    }

    private val pendingDtmfStops = mutableMapOf<String, Future<*>>()
    private val _dtmfDigits = MutableStateFlow<Map<String, String>>(emptyMap())
    val dtmfDigits = _dtmfDigits.asStateFlow()

    private val _calls = MutableStateFlow<List<CallInfo>>(emptyList())
    val calls: StateFlow<List<CallInfo>> = _calls.asStateFlow()

    /** Final snapshot of the last removed call when it ended in error. The
     *  calls list may already be empty by the time the UI collects it (state
     *  change and removal can conflate), but the cause must still be shown. */
    private val _endedCall = MutableStateFlow<CallInfo?>(null)
    val endedCall: StateFlow<CallInfo?> = _endedCall.asStateFlow()

    private val _audio = MutableStateFlow(CallAudioUiState())
    val audio: StateFlow<CallAudioUiState> = _audio.asStateFlow()

    // Keyed by owner so the surfaces never stomp each other: the newest
    // attach wins, and a detach falls back to the survivor — an ended ARK
    // call must not strand an ongoing carrier call without working mute
    // and speaker buttons, or the other way around.
    private val audioControllers = LinkedHashMap<AudioControllerOwner, InCallAudioController>()

    private val audioController: InCallAudioController?
        get() = audioControllers.values.lastOrNull()

    @Synchronized
    fun attachAudioController(owner: AudioControllerOwner, controller: InCallAudioController) {
        audioControllers.remove(owner)
        audioControllers[owner] = controller
    }

    @Synchronized
    fun detachAudioController(owner: AudioControllerOwner) {
        routes.remove(owner)
        audioControllers.remove(owner)
    }

    private val _inCallUiVisible = MutableStateFlow(false)

    /** True while InCallActivity is resumed; arms the proximity screen-off. */
    val inCallUiVisible: StateFlow<Boolean> = _inCallUiVisible.asStateFlow()

    @Synchronized
    fun onInCallUiVisibility(visible: Boolean) {
        _inCallUiVisible.value = visible
        removeBackgroundTaskIfEnded()
    }

    private fun removeBackgroundTaskIfEnded() {
        if (removeTaskWhenHidden && !_inCallUiVisible.value) {
            removeTaskWhenHidden = false
            removeCallTask()
        }
    }

    @Synchronized
    fun onCallAdded(handle: CallHandle) {
        if (DIAG) record(E.control_added) { localId(handle.id) }
        removeTaskWhenHidden = false
        if (handle.id !in handles && mapTelecomState(handle.telecomState) == CallStatus.RINGING) {
            awaitingSpeaker += handle.id
        }
        handles[handle.id] = handle
        _endedCall.value = null
        publish()
    }

    @Synchronized
    fun onCallChanged() = publish()

    /** The error explanation was shown and dismissed — nothing pends anymore. */
    @Synchronized
    fun clearEndedCall() {
        _endedCall.value = null
    }

    @Synchronized
    fun onCallRemoved(id: String) {
        if (DIAG) record(E.control_removed) { localId(id) }
        val removed = handles.remove(id) ?: return
        awaitingSpeaker.remove(id)
        if (handles.values.none { it.viaArkCall == removed.viaArkCall }) {
            routes.remove(if (removed.viaArkCall) AudioControllerOwner.ARK else AudioControllerOwner.CARRIER)
        }
        if (removed.disconnectError != null) {
            _endedCall.value = infoOf(removed).copy(status = CallStatus.DISCONNECTED)
        }
        pendingDtmfStops.remove(id)?.cancel(false)
        _dtmfDigits.value -= id
        publish()
        removeTaskWhenHidden = handles.isEmpty() && _endedCall.value == null
        removeBackgroundTaskIfEnded()
    }

    @Synchronized
    fun answer(id: String) {
        if (DIAG) record(E.control_answer) { localId(id) }
        val handle = handles[id]?.takeIf { mapTelecomState(it.telecomState) == CallStatus.RINGING } ?: return
        answering(id)
        // The ARK coordinator stops the ring after its microphone check.
        if (!handle.viaArkCall) stopRinging(id)
        handle.answer()
    }

    @Synchronized
    fun reject(id: String) {
        if (DIAG) record(E.control_reject) { localId(id) }
        val handle = handles[id]?.takeIf { mapTelecomState(it.telecomState) == CallStatus.RINGING } ?: return
        stopRinging(id)
        handle.reject()
    }

    @Synchronized
    fun hangUpOngoing(id: String) {
        handles[id]?.takeIf { mapTelecomState(it.telecomState).isOffHook }?.disconnect()
    }

    @Synchronized
    fun hangUp(id: String) {
        if (DIAG) record(E.control_hangup) { localId(id) }
        val handle = handles[id] ?: return
        if (mapTelecomState(handle.telecomState) == CallStatus.RINGING) stopRinging(id)
        handle.disconnect()
    }

    @Synchronized
    fun toggleHold(id: String) {
        if (DIAG) record(E.control_hold) { localId(id) }
        val handle = handles[id] ?: return
        if (mapTelecomState(handle.telecomState) == CallStatus.HOLDING) handle.unhold() else handle.hold()
    }

    @Synchronized
    fun playDtmf(id: String, digit: Char) {
        val handle = handles[id] ?: return
        if (digit !in "0123456789*#" || handle.viaArkCall) return
        if (mapTelecomState(handle.telecomState) == CallStatus.DISCONNECTED) return
        // A rapid second digit must not be cut short by the previous digit's
        // stop task: replace the pending stop and end the old tone now.
        pendingDtmfStops[id]?.let { if (it.cancel(false)) handle.stopDtmf() }
        handle.playDtmf(digit)
        _dtmfDigits.value += id to (_dtmfDigits.value[id].orEmpty() + digit)
        pendingDtmfStops[id] = scheduleDtmfStop { handle.stopDtmf() }
    }

    fun toggleMute() {
        if (DIAG) record(E.control_mute)
        audioController?.applyMuted(!_audio.value.muted)
    }

    @Synchronized
    fun toggleSpeaker() {
        if (DIAG) record(E.control_speaker)
        awaitingSpeaker.clear()
        audioController?.applyRoute(speaker = !_audio.value.speakerOn)
    }

    fun onAudioStateChanged(muted: Boolean, speakerOn: Boolean, earpiece: Boolean = false) {
        if (DIAG) record(E.audio_state) {
            flag(K.muted, muted)
            flag(K.speaker, speakerOn)
            flag(K.earpiece, earpiece)
        }
        _audio.value = CallAudioUiState(muted = muted, speakerOn = speakerOn, earpiece = earpiece)
    }

    private fun infoOf(handle: CallHandle) = CallInfo(
        id = handle.id,
        number = handle.number,
        displayName = handle.displayName,
        status = mapTelecomState(handle.telecomState),
        connectedAtMillis = handle.connectTimeMillis.takeIf { it > 0 },
        simAccountId = handle.simAccountId,
        disconnectError = handle.disconnectError,
        viaArkCall = handle.viaArkCall,
        canIdentify = handle.canIdentify,
        linkedNumbers = handle.linkedNumbers,
    )

    private fun publish() {
        val next = handles.values.map(::infoOf)
        for (old in _calls.value) {
            if (old.status == CallStatus.RINGING &&
                next.none { it.id == old.id && it.status == CallStatus.RINGING }) {
                stopRinging(old.id)
            }
        }
        _calls.value = next
        considerSpeaker()
    }
}
