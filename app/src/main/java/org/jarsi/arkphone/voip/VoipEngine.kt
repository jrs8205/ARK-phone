package org.jarsi.arkphone.voip

import org.jarsi.arkphone.diagnostics.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.receiveAsFlow
import org.jarsi.arkphone.data.ArkIdentity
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
internal const val CONNECT_TIMEOUT_MS = 8_000L

/**
 * The offer window starts at readiness. A reach-query wake answers "online" the moment the socket
 * connects, but the caller's offer follows that reply by its own TURN fetch
 * and offer creation — 1-2 s in the field — and a phone that has already
 * dropped its wake lock does not process it (field-hit 2026-09-21 16:12:
 * offer window closed at +1 s, offer arrived at +1.5 s, carrier fallback).
 */
const val WAKE_OFFER_WINDOW_MS: Long = 6_000L

/** Slack for a ring to reach Telecom before the wake lock drops. */
const val WAKE_RING_MARGIN_MS: Long = 500L

/** Absolute FCM hold budget from push entry, including connection and ring margin. */
internal const val WAKE_HOLD_MS = 9_500L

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
    @param:ApplicationScope private val scope: CoroutineScope,
    private val network: InboxNetwork = InboxNetwork { it(Unit) },
) {
    private val connectMutex = Mutex()

    private val networkLock = Any()
    private var defaultNetwork: Any? = null
    @Volatile private var client: SignalingClient? = null
    private var credentials: ArkIdentity? = null
    private var collector: Job? = null
    private val calls = Channel<IncomingArkCall>(64)
    val incomingCalls = calls.receiveAsFlow().filter { call ->
        call.stillCurrent().also { if (!it) call.handled() }
    }
    private val ringCount = MutableStateFlow(0)

    init {
        network.observe { value ->
            synchronized(networkLock) {
                defaultNetwork = value
                client?.networkChanged(value)
            }
        }
    }

    // Replayed with sequence stamps: a ringing session is created a few
    // dispatches AFTER its offer was emitted, and without replay every frame
    // in that gap (candidates, even the call-end that cancels the ring) was
    // gone before the session could subscribe. The stamp lets each session
    // skip everything older than its own call.
    private val _signals = MutableSharedFlow<StampedSignal>(replay = 128, extraBufferCapacity = 128)
    val signals: SharedFlow<StampedSignal> = _signals.asSharedFlow()
    @Volatile private var signalSeq = 0L

    fun currentSignalSeq(): Long = signalSeq

    /**
     * Keep the messaging service active through connection, the offer wait and
     * the ring margin. False means the overall push deadline interrupted the wait.
     * Completion alone does not imply a call rang.
     */
    suspend fun awaitWake(began: Long = network.nowMs()): Boolean {
        val remaining = WAKE_HOLD_MS - (network.nowMs() - began)
        return withTimeoutOrNull(remaining) { waitForRing(began) } != null
    }

    private suspend fun waitForRing(began: Long) {
        if (DIAG) record(E.wake_force) {
            ref(K.client, client)
            choice(K.state, client?.connectionState?.value)
        }
        val ringsBefore = ringCount.value
        val job = if (DIAG) kotlin.coroutines.coroutineContext[Job] else null
        if (DIAG) record(E.connect_wake) {
            ref(K.request, job)
            since(began)
        }
        val rings = if (connect(wake = true)) {
            if (DIAG) record(E.wake_wait_offer) {
                since(began)
                num(K.timeoutMs, WAKE_OFFER_WINDOW_MS)
            }
            withTimeoutOrNull(WAKE_OFFER_WINDOW_MS) { ringCount.first { it != ringsBefore } }
        } else {
            if (DIAG) record(E.wake_connect_failed) { since(began) }
            null
        }
        if (DIAG) record(if (rings == null) E.wake_offer_timeout else E.wake_ring_emitted) {
            since(began)
            num(K.rings, rings)
            num(K.delayMs, WAKE_RING_MARGIN_MS)
        }
        delay(WAKE_RING_MARGIN_MS)
        if (DIAG) record(E.wake_margin_done) { since(began) }
    }

    suspend fun reconcileIdentity(identity: ArkIdentity?) = connectMutex.withLock {
        if (identity?.code != credentials?.code || identity?.deviceToken != credentials?.deviceToken) drop()
    }

    suspend fun dropClient() = connectMutex.withLock { drop() }

    private fun drop() {
        val started = traceTime()
        if (DIAG) record(E.engine_drop_request) {
            flag(K.locked, connectMutex.isLocked)
            ref(K.client, client)
        }
        synchronized(networkLock) {
            client?.stop()
            collector?.cancel()
            if (DIAG) record(E.engine_drop) {
                ref(K.client, client)
                since(started)
            }
            client = null
            credentials = null
        }
    }

    /** True once the inbox socket is open. False when this device has no identity. */
    suspend fun connect(wake: Boolean = false): Boolean {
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
            // A thawed process can dial with its existing authenticated client.
            val identity = credentials ?: identityRepository.identity.first()
            if (DIAG) record(E.connect_identity) {
                ref(K.request, request)
                peer(identity?.code)
                flag(K.available, identity != null)
                flag(K.reused, client != null)
                since(start)
            }
            if (identity == null) return false
            client?.also { if (wake) it.wake() } ?: SignalingClient(
                connector = connector,
                workerUrl = config.workerUrl,
                code = identity.code,
                deviceToken = identity.deviceToken,
                scope = scope,
                nowMs = network::nowMs,
            ).also { created ->
                credentials = identity
                startCollecting(created)
                if (DIAG) record(E.connect_new) {
                    ref(K.client, created)
                    ref(K.request, request)
                    since(start)
                }
                synchronized(networkLock) {
                    client = created
                    created.start(defaultNetwork)
                }
            }
        }
        if (DIAG) record(E.connect_wait_open) {
            ref(K.request, request)
            ref(K.client, active)
            choice(K.state, active.connectionState.value)
            num(K.timeoutMs, CONNECT_TIMEOUT_MS)
            since(start)
        }
        fun report(connected: Boolean) {
            if (DIAG) record(if (connected) E.connect_ready else E.connect_timeout) {
                ref(K.request, request)
                ref(K.client, active)
                flag(K.current, active === client)
                choice(K.state, active.connectionState.value)
                since(start)
            }
        }
        val opened = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            active.awaitReady { report(true) }
        } ?: false
        if (!opened) report(false)
        return opened
    }

    suspend fun reach(peerCode: String, timeoutMs: Long): ReachResult =
        withTimeoutOrNull(timeoutMs) {
            val job = if (DIAG) kotlin.coroutines.coroutineContext[Job] else null
            if (DIAG) record(E.connect_reach) {
                peer(peerCode)
                num(K.timeoutMs, timeoutMs)
                ref(K.request, job)
            }
            if (!connect()) return@withTimeoutOrNull ReachResult.FAILED
            val active = client ?: return@withTimeoutOrNull ReachResult.FAILED
            active.reach(peerCode, timeoutMs)
        } ?: ReachResult.TIMEOUT

    fun send(message: SignalingMessage): Boolean {
        val active = client
        if (DIAG && active == null) record(E.engine_unsent) { frame(message) }
        return active?.send(message) ?: false
    }

    private fun startCollecting(created: SignalingClient) {
        collector = scope.launch {
            if (DIAG) launch {
                created.connectionState.collect { state ->
                    record(E.engine_state) {
                        ref(K.client, created)
                        choice(K.state, state)
                        flag(K.current, client === created)
                    }
                    deviceSnapshot()
                }
            }
            val inbox = InboxReceiver(created, this, network::nowMs, { client === created },
                { ringCount.value++ }, calls) { message ->
                val seq = ++signalSeq
                _signals.emit(StampedSignal(seq, message))
                seq
            }
            for (event in created.events) inbox.accept(event)
        }
    }
}
