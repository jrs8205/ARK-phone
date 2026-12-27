package org.jarsi.arkphone.voip

import org.jarsi.arkphone.diagnostics.*
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jarsi.arkphone.data.ArkIdentityRepository
import org.jarsi.arkphone.di.ApplicationScope
import javax.inject.Inject
import javax.inject.Singleton

/** How long the buffered flush is collected before anything is allowed to ring. */
const val FLUSH_DRAIN_MS: Long = 500L

/** How long connecting may take before the inbox is treated as unreachable. */
private const val CONNECT_TIMEOUT_MS = 8_000L

/**
 * How long a woken inbox keeps the phone up for the caller's offer once the
 * socket is open. A reach-query wake answers "online" the moment the socket
 * connects, but the caller's offer follows that reply by its own TURN fetch
 * and offer creation — 1-2 s in the field — and a phone that has already
 * dropped its wake lock does not process it (field-hit 2026-09-21 16:12:
 * offer window closed at +1 s, offer arrived at +1.5 s, carrier fallback).
 */
const val WAKE_OFFER_WINDOW_MS: Long = 6_000L

/** Slack for a ring to reach Telecom before the wake lock drops. */
const val WAKE_RING_MARGIN_MS: Long = 500L

/**
 * The one long-lived piece of VoIP state in the process: this device's inbox
 * socket, the flush reconciliation that decides what rings, and the reach
 * pre-check the routing branch uses.
 */
@Singleton
class VoipEngine @Inject constructor(
    private val identityRepository: ArkIdentityRepository,
    private val connector: WebSocketConnector,
    private val config: VoipConfig,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val connectMutex = Mutex()

    private var client: SignalingClient? = null
    private val clientJobs = mutableListOf<Job>()
    private var drainJob: Job? = null

    private var draining = false
    private val drained = mutableListOf<SignalingMessage>()

    private val _incomingCalls = MutableSharedFlow<IncomingArkCall>(extraBufferCapacity = 8)
    val incomingCalls: SharedFlow<IncomingArkCall> = _incomingCalls.asSharedFlow()

    // Replayed with sequence stamps: a ringing session is created a few
    // dispatches AFTER its offer was emitted, and without replay every frame
    // in that gap (candidates, even the call-end that cancels the ring) was
    // gone before the session could subscribe. The stamp lets each session
    // skip everything older than its own call.
    private val _signals = MutableSharedFlow<StampedSignal>(replay = 64, extraBufferCapacity = 64)
    val signals: SharedFlow<StampedSignal> = _signals.asSharedFlow()
    private var signalSeq = 0L

    fun currentSignalSeq(): Long = signalSeq

    /**
     * The FCM wake path. Returns only once the inbox is connected and the
     * flush drain has had time to ring, so the messaging service can hold its
     * process priority and wake lock over the whole window — a wake that
     * merely launched a detached coroutine used to die with the service on a
     * dozing phone.
     */
    suspend fun awaitWake() {
        val began = traceTime()
        if (DIAG) record(E.wake_force) {
            ref(K.client, client)
            choice(K.state, client?.connectionState?.value)
        }
        val ringsBefore = ringCount.value
        // A wake means the worker no longer trusts our socket, and only a NEW
        // connection flushes the queued offer — a half-open socket still
        // cached as CONNECTED would strand the call.
        client?.forceReconnect()
        val job = if (DIAG) kotlin.coroutines.coroutineContext[Job] else null
        if (DIAG) record(E.connect_wake) {
            ref(K.request, job)
            since(began)
        }
        if (!connect()) {
            if (DIAG) record(E.wake_connect_failed) { since(began) }
            return
        }
        // A buffered offer rings out of the drain within FLUSH_DRAIN_MS; a
        // reach-query wake rings only once the caller's offer lands, a second
        // or two after our reply. Either way the phone stays up until the
        // ring — or the window closes on a caller who gave up.
        if (DIAG) record(E.wake_wait_offer) {
            since(began)
            num(K.timeoutMs, WAKE_OFFER_WINDOW_MS)
        }
        val rings = withTimeoutOrNull(WAKE_OFFER_WINDOW_MS) { ringCount.first { it != ringsBefore } }
        if (DIAG) record(if (rings == null) E.wake_offer_timeout else E.wake_ring_emitted) {
            since(began)
            num(K.rings, rings)
            num(K.delayMs, WAKE_RING_MARGIN_MS)
        }
        delay(WAKE_RING_MARGIN_MS)
        if (DIAG) record(E.wake_margin_done) { since(began) }
    }

    /**
     * Drops the inbox client so the next [connect] dials under whatever
     * identity the repository holds NOW. A backup restore swaps the identity
     * in place, and the client was built around the old code and token.
     */
    suspend fun dropClient() {
        val started = traceTime()
        if (DIAG) record(E.engine_drop_request) {
            flag(K.locked, connectMutex.isLocked)
            ref(K.client, client)
        }
        connectMutex.withLock {
            if (DIAG) record(E.engine_drop) {
                ref(K.client, client)
                flag(K.draining, draining)
                num(K.count, drained.size)
                since(started)
            }
            clientJobs.forEach { it.cancel() }
            clientJobs.clear()
            // The drain belongs to the old client too: left alive it would
            // flush the replacement's buffer at the old deadline.
            if (DIAG && drainJob?.isActive == true) record(E.drain_cancelled) { num(K.count, drained.size) }
            drainJob?.cancel()
            drainJob = null
            client?.stop()
            client = null
            draining = false
            drained.clear()
        }
    }

    /** True once the inbox socket is open. False when this device has no identity. */
    suspend fun connect(): Boolean {
        // A checkout without arkphone.voip.workerUrl must be a silent no-op,
        // not a crash inside OkHttp's URL parser.
        val start = traceTime()
        val request = if (DIAG) kotlin.coroutines.coroutineContext[Job] else null
        if (DIAG) record(E.connect_begin) {
            ref(K.request, request)
            ref(K.client, client)
            flag(K.locked, connectMutex.isLocked)
        }
        if (config.workerUrl.isBlank()) {
            if (DIAG) record(E.connect_unconfigured) { ref(K.request, request) }
            return false
        }
        val active = connectMutex.withLock {
            if (DIAG) record(E.connect_lock_acquired) {
                ref(K.request, request)
                since(start)
            }
            val identity = identityRepository.identity.first()
            if (DIAG) record(E.connect_identity) {
                ref(K.request, request)
                peer(identity?.code)
                flag(K.available, identity != null)
                flag(K.reused, client != null)
                since(start)
            }
            if (identity == null) return false
            client ?: SignalingClient(
                connector = connector,
                workerUrl = config.workerUrl,
                code = identity.code,
                deviceToken = identity.deviceToken,
                scope = scope,
            ).also { created ->
                client = created
                startCollecting(created)
                if (DIAG) record(E.connect_new) {
                    ref(K.client, created)
                    ref(K.request, request)
                    since(start)
                }
                created.start()
            }
        }
        if (DIAG) record(E.connect_wait_open) {
            ref(K.request, request)
            ref(K.client, active)
            choice(K.state, active.connectionState.value)
            num(K.timeoutMs, CONNECT_TIMEOUT_MS)
            since(start)
        }
        val opened = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            active.connectionState.first { it == SignalingConnectionState.CONNECTED }
            true
        } ?: false
        if (DIAG) record(if (opened) E.connect_ready else E.connect_timeout) {
            ref(K.request, request)
            ref(K.client, active)
            flag(K.current, active === client)
            choice(K.state, active.connectionState.value)
            since(start)
        }
        return opened
    }

    /**
     * The routing pre-check; false whenever anything at all is uncertain.
     * [timeoutMs] caps the WHOLE check: a cold own-socket connect must eat
     * into the budget, not stack its 8 s in front of it — the promise to the
     * user is one bounded wait before the carrier takes over.
     */
    suspend fun reach(peerCode: String, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            val job = if (DIAG) kotlin.coroutines.coroutineContext[Job] else null
            if (DIAG) record(E.connect_reach) {
                peer(peerCode)
                num(K.timeoutMs, timeoutMs)
                ref(K.request, job)
            }
            if (!connect()) return@withTimeoutOrNull false
            val active = client ?: return@withTimeoutOrNull false
            active.reach(peerCode, timeoutMs)
        } ?: false

    fun send(message: SignalingMessage): Boolean {
        val active = client
        if (DIAG && active == null) record(E.engine_unsent) { frame(message) }
        return active?.send(message) ?: false
    }

    private fun startCollecting(created: SignalingClient) {
        clientJobs += scope.launch {
            created.connectionState.collect { state ->
                if (DIAG) record(E.engine_state) {
                    ref(K.client, created)
                    choice(K.state, state)
                    flag(K.current, client === created)
                }
                if (state == SignalingConnectionState.CONNECTED) beginDrain()
                if (DIAG) deviceSnapshot()
            }
        }
        clientJobs += scope.launch {
            created.incoming.collect { message ->
                if (DIAG) record(E.engine_receive) {
                    ref(K.client, created)
                    frame(message)
                    flag(K.draining, draining)
                }
                if (DIAG && draining) record(E.drain_buffer) {
                    frame(message)
                    num(K.count, drained.size + 1)
                }
                if (draining) drained += message else dispatch(message)
            }
        }
    }

    private fun beginDrain() {
        if (DIAG) record(E.drain_begin) {
            ref(K.client, client)
            flag(K.draining, draining)
            num(K.delayMs, FLUSH_DRAIN_MS)
        }
        if (draining) return
        draining = true
        drained.clear()
        drainJob = scope.launch {
            val began = traceTime()
            delay(FLUSH_DRAIN_MS)
            val batch = drained.toList()
            drained.clear()
            draining = false
            batch.forEach {
                val ok = _signals.tryEmit(StampedSignal(++signalSeq, it))
                if (DIAG) record(E.drain_frame) {
                    frame(it)
                    num(K.signal, signalSeq)
                    flag(K.accepted, ok)
                }
            }
            // The in-batch candidates ride in iceCandidates; the replay filter
            // starts right after the batch, so nothing arrives twice.
            val call = reconcileFlush(batch)?.copy(sinceSeq = signalSeq)
            if (DIAG) record(E.drain_done) {
                since(began)
                num(K.count, batch.size)
                flag(K.ringing, call != null)
                peer(call?.fromCode)
                callId(call?.callId)
                ref(K.client, client)
            }
            if (batch.isNotEmpty() || call != null) {
                Log.i(TAG, "ARK flush drained=${batch.size} ring=${call?.fromCode}")
            }
            call?.let { ring(it) }
        }
    }

    private fun dispatch(message: SignalingMessage) {
        val seq = ++signalSeq
        val ok = _signals.tryEmit(StampedSignal(seq, message))
        if (DIAG) record(E.engine_dispatch) {
            frame(message)
            num(K.signal, seq)
            flag(K.accepted, ok)
        }
        // sinceSeq is the offer's own stamp: the session seeds the offer via
        // the ring, and replay hands it every frame that came after.
        reconcileFlush(listOf(message))?.let { ring(it.copy(sinceSeq = seq)) }
    }

    // Counts rings so a wake can hold until one lands, however it arrived.
    private val ringCount = MutableStateFlow(0)

    private fun ring(call: IncomingArkCall) {
        val emitted = _incomingCalls.tryEmit(call)
        Log.i(TAG, "ARK ring from=${call.fromCode} emitted=$emitted")
        if (DIAG) record(E.engine_ring) {
            peer(call.fromCode)
            callId(call.callId)
            flag(K.accepted, emitted)
            num(K.listeners, _incomingCalls.subscriptionCount.value)
        }
        ringCount.value++
    }

    private companion object {
        const val TAG = "ArkPhone"
    }
}
