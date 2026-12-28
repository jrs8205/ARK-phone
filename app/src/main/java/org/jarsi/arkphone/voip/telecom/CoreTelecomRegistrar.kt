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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.jarsi.arkphone.di.ApplicationScope
import javax.inject.Inject
import javax.inject.Singleton

/** The suspend boundary of CallsManager.addCall, including its late control callback. */
internal fun interface TelecomAddCall {
    suspend fun addCall(
        callAttributes: CallAttributesCompat,
        onAnswer: suspend (Int) -> Unit,
        onDisconnect: suspend (DisconnectCause) -> Unit,
        onSetActive: suspend () -> Unit,
        onSetInactive: suspend () -> Unit,
        block: CallControlScope.() -> Unit,
    )
}

/**
 * Real `androidx.core.telecom` registration. `addCall` suspends for the whole
 * call session, so it runs in its own job and the scope it hands back is kept
 * for `setActive` and `disconnect`.
 */
@Singleton
class CoreTelecomRegistrar internal constructor(
    private val scope: CoroutineScope,
    private val register: () -> Unit,
    private val callsManager: TelecomAddCall,
) : VoipTelecom {
    @Inject constructor(
        @ApplicationContext context: Context,
        @ApplicationScope scope: CoroutineScope,
    ) : this(scope, CallsManager(context))

    private constructor(scope: CoroutineScope, manager: CallsManager) : this(
        scope,
        { manager.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) },
        TelecomAddCall(manager::addCall),
    )

    private var registered = false

    private class Registration(val id: String) {
        val control = CompletableDeferred<CallControlScope?>()
        lateinit var job: Job
    }

    private var active: Registration? = null
    private val currentId get() = active?.id
    private var lastRelease = CompletableDeferred(Unit)
    private var endpointJob: Job? = null
    private var controlScope: CallControlScope? = null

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
            register()
            registered = true
        }
        val incoming = handle.telecomState == android.telecom.Call.STATE_RINGING
        val registration = Registration(handle.id)
        active = registration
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
        // Publish the job before Main.immediate can run an inline refusal or removal.
        val previousRelease = lastRelease
        registration.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Telecom rejects a second incoming call while the first is still ringing.
                previousRelease.await()
                if (active !== registration) return@launch
                if (DIAG) record(E.telecom_register) { localId(handle.id) }
                Log.i(TAG, "ARK addCall begins id=${handle.id}")
                // Use the latest name if a previous release kept this registration waiting.
                val attributes = CallAttributesCompat(
                    displayName = handle.displayName ?: handle.number.orEmpty(),
                    address = Uri.fromParts("tel", handle.number.orEmpty(), null),
                    direction = if (incoming) {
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
                callsManager.addCall(
                    callAttributes = attributes,
                    onAnswer = {
                        if (DIAG) record(E.telecom_answer) { localId(handle.id) }
                        // Core-Telecom reports an unsuccessful transaction to
                        // Telecom if the answer callback cannot complete.
                        // 1.0.1 rethrows after replying false. Cancellation
                        // terminates the callback without crashing its parent.
                        if (active !== registration || !onSystemAnswer()) {
                            throw kotlinx.coroutines.CancellationException("ARK answer unavailable")
                        }
                    },
                    onDisconnect = { cause ->
                        if (DIAG) record(E.telecom_disconnect) {
                            localId(handle.id)
                            num(K.disconnect, cause.code)
                        }
                        if (active === registration) onSystemDisconnect()
                    },
                    onSetActive = { if (DIAG) record(E.telecom_active) { localId(handle.id) } },
                    onSetInactive = { if (DIAG) record(E.telecom_inactive) { localId(handle.id) } },
                ) {
                    // Even a removed call still owes Telecom a disconnect on this control.
                    registration.control.complete(this)
                    if (active !== registration) return@addCall
                    controlScope = this
                    if (DIAG) record(E.telecom_ready) { localId(handle.id) }
                    onReady()
                    if (active !== registration) return@addCall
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
                if (active === registration) onFailed()
            } finally {
                // Refusal or removal before submission leaves no control to wait for.
                registration.control.complete(null)
            }
        }
        registration.job.start()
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
        val registration = active
        if (registration == null || registration.id != id) {
            onReleased()
            return
        }
        active = null
        controlScope = null
        pendingAnswer = false
        pendingSpeaker = null
        endpointJob?.cancel()
        endpointJob = null
        endpoints = emptyList()
        // Publish the gate before launch. Keep only a completion signal for the next
        // add, never the old job with its call handle and callbacks.
        val released = CompletableDeferred<Unit>()
        lastRelease = released
        scope.launch {
            val result = runCatching {
                withTimeout(RELEASE_TIMEOUT_MS) {
                    registration.control.await()?.disconnect(DisconnectCause(DisconnectCause.LOCAL))
                }
            }
            if (DIAG) record(E.telecom_released) {
                localId(id)
                num(K.disconnect, DisconnectCause.LOCAL)
                flag(K.ok, result.getOrNull() is androidx.core.telecom.CallControlResult.Success)
                result.exceptionOrNull()?.let { failure(it) }
            }
            registration.job.cancel()
            onReleased()
        }.invokeOnCompletion { released.complete(Unit) }
    }

    private companion object {
        // Match the existing registration budget. A lost platform reply must not stall later calls.
        const val RELEASE_TIMEOUT_MS = 5_000L
        const val TAG = "ArkPhone"
    }
}
