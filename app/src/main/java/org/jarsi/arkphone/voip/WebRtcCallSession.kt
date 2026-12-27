package org.jarsi.arkphone.voip

import org.jarsi.arkphone.diagnostics.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val MICROPHONE_FAILED = "microphone-failed"

sealed interface VoipCallState {
    data object Idle : VoipCallState
    data object Connecting : VoipCallState
    data class Ringing(val offerSdp: String) : VoipCallState
    data object InCall : VoipCallState
    data class Ended(val reason: String) : VoipCallState
}

class WebRtcCallSession(
    private val signaling: CallSignaling,
    private val adapterFactory: PeerConnectionAdapterFactory,
    private val turnFetcher: suspend () -> List<IceServerConfig>?,
    private val scope: CoroutineScope,
    private val peerId: String,
    initialOfferSdp: String? = null,
    initialRemoteCandidates: List<String> = emptyList(),
    initialCallId: String? = null,
    private var technicalEnds: Boolean = false,
) : VoipMediaSession {
    private val _state = MutableStateFlow<VoipCallState>(VoipCallState.Idle)
    override val state: StateFlow<VoipCallState> = _state.asStateFlow()

    private val _peerRinging = MutableStateFlow(false)
    override val peerRinging: StateFlow<Boolean> = _peerRinging.asStateFlow()

    override fun notifyRinging() {
        if (DIAG) record(E.session_notify) { callId(callId) }
        if (_state.value !is VoipCallState.Ringing) return
        signaling.send(frame(SignalingTypes.CALL_RINGING))
    }

    // The one call this session is. The caller mints it, the callee adopts it
    // from the offer; a frame stamped for any other call — a stale end resent
    // out of a dead socket's queue — must not touch this one. Null from an
    // older build's frame is accepted unchecked.
    private var outgoing = false
    private var callId: String = initialCallId ?: java.util.UUID.randomUUID().toString()

    var relayOnly: Boolean = false

    var activeAdapter: PeerConnectionAdapter? = null
        private set

    private var adapterJob: Job? = null

    // libwebrtc rejects addIceCandidate until the remote description is set, so
    // candidates arriving before that (receiver: before Answer is pressed) are
    // held here and flushed once the description lands.
    private val pendingRemoteCandidates = mutableListOf<String>()
    private var remoteDescriptionSet = false

    init {
        if (initialOfferSdp != null) _state.value = VoipCallState.Ringing(initialOfferSdp)
        if (DIAG) record(E.session_create) {
            callId(callId)
            peer(peerId)
            ref(K.session, this@WebRtcCallSession)
            callState(_state.value)
            num(K.count, initialRemoteCandidates.size)
        }
        // Candidates that arrived in the same inbox flush as the offer were
        // emitted before this session existed; without this seed they are gone.
        pendingRemoteCandidates += initialRemoteCandidates
        scope.launch {
            signaling.incoming.collect { message -> onSignal(message) }
        }
    }

    // The TURN fetch started ahead of the offer; null once consumed or when
    // it came back empty, so openAdapter fetches afresh.
    private var preparedIceServers: Deferred<List<IceServerConfig>?>? = null

    override fun prepare() {
        if (_state.value != VoipCallState.Idle || preparedIceServers != null) return
        if (DIAG) record(E.session_prepare) { callId(callId) }
        preparedIceServers = scope.async { turnFetcher() }
    }

    private suspend fun fetchIceServers(): List<IceServerConfig>? {
        val prepared = preparedIceServers
        preparedIceServers = null
        return prepared?.await() ?: turnFetcher()
    }

    override fun placeCall() {
        if (_state.value != VoipCallState.Idle) return
        outgoing = true
        _state.value = VoipCallState.Connecting
        if (DIAG) record(E.session_state) {
            callId(callId)
            callState(_state.value)
        }
        scope.launch {
            val adapter = openAdapter(notifyPeer = false) ?: return@launch
            val offer = media { adapter.createOfferSdp() }
            if (offer == null) {
                // The peer knows nothing yet; die quietly and let the
                // coordinator route the call over the carrier instead.
                end("media-error", notifyPeer = false)
                return@launch
            }
            if (activeAdapter !== adapter) return@launch
            signaling.send(frame(SignalingTypes.CALL_OFFER) {
                put("sdp", offer)
                put("technicalEnds", true)
            })
        }
    }

    /** Every frame this session emits is stamped with its call id. */
    private fun frame(
        type: String,
        build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ) = SignalingMessage(
        type = type,
        to = peerId,
        payload = buildJsonObject {
            put("callId", callId)
            build()
        },
    )

    override fun answer() {
        val ringing = _state.value as? VoipCallState.Ringing ?: return
        _state.value = VoipCallState.Connecting
        if (DIAG) record(E.session_state) {
            callId(callId)
            callState(_state.value)
        }
        scope.launch {
            val adapter = openAdapter(notifyPeer = true) ?: return@launch
            val answer = media { adapter.createAnswerSdp(ringing.offerSdp) }
            if (answer == null) {
                // A malformed remote offer must end the call, not the process.
                end("media-error", notifyPeer = true)
                return@launch
            }
            if (activeAdapter !== adapter) return@launch
            remoteDescriptionSet = true
            flushPendingCandidates(adapter)
            signaling.send(frame(SignalingTypes.CALL_ANSWER) { put("sdp", answer) })
        }
    }

    /** libwebrtc surfaces bad SDP as exceptions; only cancellation may pass. */
    private suspend fun <T> media(block: suspend () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        if (DIAG) record(E.session_media_error) {
            callId(callId)
            failure(e)
        }
        null
    }

    override fun reject() {
        if (DIAG) record(E.session_reject) { callId(callId) }
        if (_state.value !is VoipCallState.Ringing) return
        signaling.send(frame(SignalingTypes.CALL_REJECT))
        end("local-reject", notifyPeer = false)
    }

    override fun microphoneFailed() {
        if (DIAG) record(E.session_mic_failed) { callId(callId) }
        if (_state.value is VoipCallState.Ended) return
        // A 1.30 caller treats ANY delivered end as deliberate. Let its existing
        // timeout run if we could not pick up. Connected calls always need an end.
        val notify = outgoing || technicalEnds || _state.value == VoipCallState.InCall
        if (notify && _state.value != VoipCallState.Idle) {
            signaling.send(frame(SignalingTypes.CALL_END) { put("reason", MICROPHONE_FAILED) })
        }
        end(MICROPHONE_FAILED, notifyPeer = false)
    }

    override fun hangUp() {
        if (DIAG) record(E.session_hangup) { callId(callId) }
        when (_state.value) {
            is VoipCallState.Ended -> return
            // The outgoing pre-check phase: nothing is on the wire yet, so no
            // peer may learn of the attempt, but the attempt itself must die —
            // otherwise the coordinator falls back to a carrier call the user
            // just cancelled.
            VoipCallState.Idle -> end("local-hangup", notifyPeer = false)
            else -> {
                signaling.send(frame(SignalingTypes.CALL_END))
                end("local-hangup", notifyPeer = false)
            }
        }
    }

    // Remembered so a mute pressed during reach or TURN setup — before any
    // adapter exists — still lands on the track the moment it is created.
    private var micEnabled = true

    override fun setMicEnabled(enabled: Boolean) {
        if (DIAG) record(E.session_audio) {
            callId(callId)
            flag(K.enabled, enabled)
        }
        micEnabled = enabled
        activeAdapter?.setMicEnabled(enabled)
    }

    fun reset() {
        if (_state.value is VoipCallState.Ended) _state.value = VoipCallState.Idle
        if (DIAG) record(E.session_reset) {
            callId(callId)
            callState(_state.value)
        }
    }

    private suspend fun openAdapter(notifyPeer: Boolean): PeerConnectionAdapter? {
        val began = traceTime()
        if (DIAG) record(E.session_turn) {
            callId(callId)
            flag(K.prepared, preparedIceServers != null)
        }
        val iceServers = fetchIceServers()
        if (DIAG) record(E.session_turn_result) {
            callId(callId)
            since(began)
            num(K.count, iceServers?.size)
        }
        if (_state.value is VoipCallState.Ended) return null
        if (iceServers == null) {
            end("no-turn", notifyPeer = notifyPeer)
            return null
        }
        // Factory failure (native init, resource exhaustion) is a media
        // failure like any other — it must end the call, not the process.
        val adapter = media { adapterFactory.create(iceServers, relayOnly) }
        if (adapter == null) {
            end("media-error", notifyPeer = notifyPeer)
            return null
        }
        adapter.setMicEnabled(micEnabled)
        activeAdapter = adapter
        if (DIAG) record(E.session_adapter) {
            callId(callId)
            ref(K.adapter, adapter)
        }
        adapterJob = scope.launch {
            adapter.events.collect { event ->
                if (activeAdapter !== adapter) return@collect
                when (event) {
                    is AdapterEvent.LocalIceCandidate -> signaling.send(
                        frame(SignalingTypes.ICE_CANDIDATE) {
                            put("candidate", event.candidateJson)
                        },
                    )
                    AdapterEvent.Connected -> {
                        _peerRinging.value = false
                        _state.value = VoipCallState.InCall
                        if (DIAG) record(E.session_state) {
                            callId(callId)
                            callState(_state.value)
                        }
                    }
                    AdapterEvent.MicrophoneFailed -> microphoneFailed()
                    AdapterEvent.Failed -> end("connection-failed", notifyPeer = true)
                }
            }
        }
        return adapter.takeIf { activeAdapter === it }
    }

    private fun onSignal(message: SignalingMessage) {
        if (DIAG) record(E.session_frame) {
            frame(message)
            ref(K.session, this@WebRtcCallSession)
        }
        // The engine socket carries every peer's frames. Server errors have no
        // from; anything else must come from THE peer of this call — any other
        // registered account is a bystander and must not get to end the call
        // or feed it candidates.
        if (message.type != SignalingTypes.ERROR && message.from != peerId) return
        // An offer STARTS a call rather than belonging to this one, and an
        // unstamped frame is an older build; everything else must be stamped
        // for THIS call — a stale end resent out of a dead socket's queue
        // used to kill the peer's next call as a phantom hang-up.
        val frameCallId = message.callStamp()
        if (message.payload?.containsKey("callId") == true && frameCallId == null) return
        if (message.type != SignalingTypes.CALL_OFFER &&
            message.type != SignalingTypes.ERROR &&
            frameCallId != null && frameCallId != callId
        ) {
            return
        }
        when (message.type) {
            SignalingTypes.CALL_OFFER -> {
                if (_state.value != VoipCallState.Idle) return
                val sdp = message.payload?.get("sdp")?.jsonPrimitive?.content ?: return
                outgoing = false
                technicalEnds = frameCallId != null && message.payload["technicalEnds"] == JsonPrimitive(true)
                frameCallId?.let { callId = it }
                _state.value = VoipCallState.Ringing(sdp)
                if (DIAG) record(E.session_state) {
                    callId(callId)
                    callState(_state.value)
                }
            }
            SignalingTypes.CALL_RINGING ->
                if (_state.value == VoipCallState.Connecting) _peerRinging.value = true
            SignalingTypes.CALL_ANSWER -> {
                // The peer picked up: ringback must die now, not when the
                // media finally connects.
                _peerRinging.value = false
                val sdp = message.payload?.get("sdp")?.jsonPrimitive?.content ?: return
                val adapter = activeAdapter ?: return
                scope.launch {
                    if (media { adapter.acceptAnswer(sdp) } == null) {
                        end("media-error", notifyPeer = true)
                        return@launch
                    }
                    if (activeAdapter !== adapter) return@launch
                    remoteDescriptionSet = true
                    flushPendingCandidates(adapter)
                }
            }
            SignalingTypes.ICE_CANDIDATE -> {
                val candidate =
                    message.payload?.get("candidate")?.jsonPrimitive?.content ?: return
                when {
                    _state.value == VoipCallState.Idle ||
                        _state.value is VoipCallState.Ended -> Unit
                    remoteDescriptionSet -> activeAdapter?.addRemoteIceCandidate(candidate)
                    else -> pendingRemoteCandidates += candidate
                }
            }
            SignalingTypes.CALL_REJECT ->
                if (_state.value != VoipCallState.Idle) end("rejected", notifyPeer = false)
            SignalingTypes.CALL_END -> {
                if (_state.value == VoipCallState.Idle || _state.value is VoipCallState.Ended) return
                val technical = message.payload?.get("reason") == JsonPrimitive(MICROPHONE_FAILED)
                if (technical && frameCallId != callId) return
                val retry = technical && outgoing && _state.value == VoipCallState.Connecting
                end(if (retry) MICROPHONE_FAILED else "peer-hangup", notifyPeer = false)
            }
            SignalingTypes.ERROR -> {
                val code = message.payload?.get("code")?.jsonPrimitive?.content ?: "error"
                // Version skew: an older worker answers a frame type it does
                // not know (call-ringing) with unknown-type — the frame was
                // advisory and the call itself is fine.
                if (code == "unknown-type") return
                if (_state.value != VoipCallState.Idle) end(code, notifyPeer = false)
            }
        }
    }

    private fun end(reason: String, notifyPeer: Boolean) {
        if (DIAG) record(E.session_end) {
            callId(callId)
            reason(reason)
            flag(K.notifyPeer, notifyPeer)
        }
        if (_state.value is VoipCallState.Ended) return
        if (notifyPeer) {
            signaling.send(frame(SignalingTypes.CALL_END))
        }
        adapterJob?.cancel()
        activeAdapter?.close()
        activeAdapter = null
        pendingRemoteCandidates.clear()
        remoteDescriptionSet = false
        _peerRinging.value = false
        _state.value = VoipCallState.Ended(reason)
        if (DIAG) record(E.session_state) {
            callId(callId)
            callState(_state.value)
        }
    }

    private fun flushPendingCandidates(adapter: PeerConnectionAdapter) {
        if (DIAG) record(E.session_candidates) {
            callId(callId)
            num(K.count, pendingRemoteCandidates.size)
        }
        pendingRemoteCandidates.forEach(adapter::addRemoteIceCandidate)
        pendingRemoteCandidates.clear()
    }
}
