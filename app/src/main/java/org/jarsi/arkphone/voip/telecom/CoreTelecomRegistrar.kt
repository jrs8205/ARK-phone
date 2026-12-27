package org.jarsi.arkphone.voip.telecom

import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.telecom.SpeakerRoutes
import android.content.Context
import android.net.Uri
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jarsi.arkphone.di.ApplicationScope
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Real `androidx.core.telecom` registration. `addCall` suspends for the whole
 * call session, so it runs in its own job and the scope it hands back is kept
 * for `setActive` and `disconnect`.
 */
@Singleton
class CoreTelecomRegistrar @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val scope: CoroutineScope,
) : VoipTelecom {

    private val callsManager = CallsManager(context)
    private var registered = false

    private var sessionJob: Job? = null
    private var endpointJob: Job? = null
    private var controlScope: CallControlScope? = null
    private var currentId: String? = null

    /** An answer that arrived before addCall handed its scope back. */
    private var pendingAnswer = false

    /**
     * A route choice that could not be applied yet — tapped before addCall
     * handed its scope back, or before Telecom advertised the endpoint. The
     * UI shows the choice optimistically, so dropping it left the audio on
     * the earpiece under a speaker icon.
     */
    private var pendingSpeaker: Boolean? = null

    /** The endpoints Telecom last advertised for the live call. */
    private var endpoints: List<CallEndpointCompat> = emptyList()

    override fun add(
        handle: VoipCallHandle,
        onReady: () -> Unit,
        onSystemAnswer: suspend () -> Boolean,
        onSystemDisconnect: () -> Unit,
        onRoutes: (SpeakerRoutes) -> Unit,
        onFailed: () -> Unit,
    ): Boolean = try {
        if (!registered) {
            callsManager.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)
            registered = true
        }
        val attributes = CallAttributesCompat(
            displayName = handle.displayName ?: handle.number.orEmpty(),
            address = Uri.fromParts("tel", handle.number.orEmpty(), null),
            direction = if (handle.telecomState == android.telecom.Call.STATE_RINGING) {
                CallAttributesCompat.DIRECTION_INCOMING
            } else {
                CallAttributesCompat.DIRECTION_OUTGOING
            },
            callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
            // Phase 1 has no hold, so the capability must not be advertised:
            // the system turned its setInactive requests (an arriving carrier
            // call, a hold request) into a dropped internet call.
            callCapabilities = 0,
        )
        currentId = handle.id
        controlScope = null
        // remove() clears the pending stash only when it still owns the
        // call; a mismatch on a torn-down path can leave a previous call's
        // answer or route choice behind, and replaying either into this
        // call would answer it unasked or flip it onto the speaker.
        pendingAnswer = false
        pendingSpeaker = null
        endpointJob?.cancel()
        endpointJob = null
        endpoints = emptyList()
        if (DIAG) record(E.telecom_add) { localId(handle.id) }
        Log.i(TAG, "ARK telecom add id=${handle.id}")
        sessionJob = scope.launch {
            try {
                // addCall suspends for the whole session, so this job stays
                // alive until the call ends or remove() cancels it.
                if (DIAG) record(E.telecom_register) { localId(handle.id) }
                Log.i(TAG, "ARK addCall begins id=${handle.id}")
                callsManager.addCall(
                    callAttributes = attributes,
                    onAnswer = {
                        if (DIAG) record(E.telecom_answer) { localId(handle.id) }
                        // Core-Telecom reports an unsuccessful transaction to
                        // Telecom if the answer callback cannot complete.
                        // 1.0.1 rethrows after replying false. Cancellation
                        // terminates the callback without crashing its parent.
                        if (!onSystemAnswer()) {
                            throw kotlinx.coroutines.CancellationException("ARK microphone unavailable")
                        }
                    },
                    onDisconnect = { cause ->
                        if (DIAG) record(E.telecom_disconnect) {
                            localId(handle.id)
                            num(K.disconnect, cause.code)
                        }
                        onSystemDisconnect()
                    },
                    onSetActive = { if (DIAG) record(E.telecom_active) { localId(handle.id) } },
                    onSetInactive = { if (DIAG) record(E.telecom_inactive) { localId(handle.id) } },
                ) {
                    if (currentId != handle.id) return@addCall
                    controlScope = this
                    if (DIAG) record(E.telecom_ready) { localId(handle.id) }
                    onReady()
                    if (currentId != handle.id) return@addCall
                    endpointJob = scope.launch {
                        var current: Int? = null
                        fun report() {
                            val route = current ?: return
                            if (endpoints.isNotEmpty()) onRoutes(SpeakerRoutes.ark(route, endpoints.map { it.type }))
                        }
                        launch {
                            currentCallEndpoint.collect {
                                if (currentId != handle.id) return@collect
                                current = it.type
                                if (DIAG) record(E.telecom_route) {
                                    localId(handle.id)
                                    num(K.route, it.type)
                                }
                                report()
                            }
                        }
                        availableEndpoints.collect {
                            if (currentId != handle.id) return@collect
                            endpoints = it
                            if (DIAG) it.forEach { endpoint -> record(E.telecom_available) { localId(handle.id); num(K.route, endpoint.type) } }
                            report()
                            // The endpoint the user already asked for may
                            // only now exist; apply the remembered choice.
                            replayPendingSpeaker(handle.id)
                        }
                    }
                    if (pendingAnswer) {
                        // The user answered faster than Telecom set up: the
                        // answer must not be dropped on the floor.
                        pendingAnswer = false
                        answered(handle.id)
                    }
                    replayPendingSpeaker(handle.id)
                    Log.i(TAG, "ARK addCall session open id=${handle.id}")
                }
                if (DIAG) record(E.telecom_ended) { localId(handle.id) }
                Log.i(TAG, "ARK addCall ended id=${handle.id}")
            } catch (e: kotlinx.coroutines.CancellationException) {
                // remove() cancelling the session job is the normal teardown,
                // not a refusal.
                throw e
            } catch (e: Exception) {
                if (DIAG) record(E.telecom_failure) {
                    localId(handle.id)
                    failure(e)
                }
                Log.w(TAG, "Telecom refused the ARK call", e)
                // add() already returned true; without this the coordinator
                // would keep ringing a call the platform never accepted.
                if (currentId == handle.id) onFailed()
            }
        }
        true
    } catch (e: Exception) {
        if (DIAG) record(E.telecom_failure) {
            localId(handle.id)
            failure(e)
        }
        Log.w(TAG, "Telecom registration failed", e)
        false
    }

    override fun answered(id: String) {
        if (DIAG) record(E.telecom_answer_request) { localId(id) }
        if (currentId != id) return
        val control = controlScope
        if (control == null) {
            pendingAnswer = true
            return
        }
        scope.launch {
            runCatching { control.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) }
                .onSuccess { result ->
                    if (DIAG) record(E.telecom_answer_result) {
                        localId(id)
                        flag(K.ok, result is androidx.core.telecom.CallControlResult.Success)
                    }
                    Log.i(TAG, "ARK telecom answer result=$result")
                }
                .onFailure { e ->
                    if (DIAG) record(E.telecom_answer_failure) {
                        localId(id)
                        failure(e)
                    }
                    Log.w(TAG, "ARK telecom answer failed", e)
                }
        }
    }

    override fun setActive(id: String) {
        if (DIAG) record(E.telecom_activate) { localId(id) }
        if (currentId != id) return
        val control = controlScope ?: return
        scope.launch {
            val result = control.setActive()
            if (DIAG) record(E.telecom_active_result) {
                localId(id)
                flag(K.ok, result is androidx.core.telecom.CallControlResult.Success)
            }
        }
    }

    override fun requestSpeaker(id: String, speakerOn: Boolean) {
        if (DIAG) record(E.telecom_speaker) {
            localId(id)
            flag(K.speaker, speakerOn)
        }
        if (currentId != id) return
        val control = controlScope
        val target = endpointFor(speakerOn)
        if (control == null || target == null) {
            pendingSpeaker = speakerOn
            return
        }
        pendingSpeaker = null
        scope.launch { runCatching { control.requestEndpointChange(target) } }
    }

    override fun requestAutomaticSpeaker(id: String) {
        if (currentId != id || pendingSpeaker != null) return
        val control = controlScope ?: return
        val target = endpointFor(true) ?: return
        scope.launch {
            if (currentId == id && target in endpoints && endpoints.all {
                    it.type == CallEndpointCompat.TYPE_EARPIECE || it.type == CallEndpointCompat.TYPE_SPEAKER
                }) {
                runCatching { control.requestEndpointChange(target) }
            }
        }
    }

    private fun endpointFor(speakerOn: Boolean): CallEndpointCompat? {
        val wanted = if (speakerOn) {
            CallEndpointCompat.TYPE_SPEAKER
        } else {
            CallEndpointCompat.TYPE_EARPIECE
        }
        return endpoints.firstOrNull { it.type == wanted }
    }

    private fun replayPendingSpeaker(id: String) {
        val speakerOn = pendingSpeaker ?: return
        requestSpeaker(id, speakerOn)
    }

    override fun remove(id: String, onReleased: () -> Unit) {
        if (DIAG) record(E.telecom_remove) {
            localId(id)
            flag(K.current, currentId == id)
        }
        if (currentId != id) {
            onReleased()
            return
        }
        val control = controlScope
        currentId = null
        controlScope = null
        pendingAnswer = false
        pendingSpeaker = null
        endpointJob?.cancel()
        endpointJob = null
        endpoints = emptyList()
        val job = sessionJob
        sessionJob = null
        scope.launch {
            val result = runCatching { control?.disconnect(DisconnectCause(DisconnectCause.LOCAL)) }
            if (DIAG) record(E.telecom_released) {
                localId(id)
                num(K.disconnect, DisconnectCause.LOCAL)
                flag(K.ok, result.getOrNull() is androidx.core.telecom.CallControlResult.Success)
                result.exceptionOrNull()?.let { failure(it) }
            }
            job?.cancel()
            onReleased()
        }
    }

    private companion object {
        const val TAG = "ArkPhone"
    }
}
