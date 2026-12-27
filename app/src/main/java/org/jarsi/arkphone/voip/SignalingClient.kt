package org.jarsi.arkphone.voip

import org.jarsi.arkphone.diagnostics.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.JsonPrimitive

/** Boundary that hides OkHttp so the client logic is unit-testable. */
interface WebSocketConnector {
    /**
     * Opens a socket. [onOpen] fires on the successful handshake, [onText] on
     * every text frame, [onClosed] once with the close code and reason on any
     * terminal close or failure.
     */
    fun connect(
        url: String,
        bearer: String,
        onOpen: () -> Unit,
        onText: (String) -> Unit,
        onClosed: (code: Int, reason: String) -> Unit,
    ): WebSocketHandle

    fun connectInbox(
        url: String,
        bearer: String,
        generation: String,
        onOpen: (Boolean) -> Unit,
        onText: (String) -> Unit,
        onClosed: (Int, String) -> Unit,
    ): WebSocketHandle = connect(url, bearer, { onOpen(false) }, onText, onClosed)
}

internal sealed interface InboxEvent {
    data object Opened : InboxEvent
    data class Received(val frame: SignalingMessage) : InboxEvent
    data object Drain : InboxEvent
}

interface WebSocketHandle {
    fun send(text: String): Boolean
    fun close()
}

enum class SignalingConnectionState { DISCONNECTED, CONNECTING, CONNECTED }

enum class ReachResult { ONLINE, LIMITED, OFFLINE, TIMEOUT, FAILED }

/**
 * The device's inbox socket. One instance per process: it opens
 * `/connect/<own code>` with the per-device bearer and stays open while the
 * app has anything to do.
 */
class SignalingClient(
    private val connector: WebSocketConnector,
    private val workerUrl: String,
    private val code: String,
    private val deviceToken: String,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : CallSignaling {
    private val _connectionState = MutableStateFlow(SignalingConnectionState.DISCONNECTED)
    val connectionState: StateFlow<SignalingConnectionState> = _connectionState.asStateFlow()

    // A single FIFO orders opens and frames, even before the engine's first collection.
    internal val events = Channel<InboxEvent>(256)
    override val incoming = events.receiveAsFlow().mapNotNull { (it as? InboxEvent.Received)?.frame }
    private val ready = MutableStateFlow<Boolean?>(null)
    private val pendingReach = mutableMapOf<String, CompletableDeferred<ReachResult>>()
    private data class Pending(val frame: SignalingMessage, val until: Long, var retries: Int = 0)
    private val resendQueue = ArrayDeque<Pending>()
    private var acknowledgements = false
    private var receipts: Job? = null
    private var network: Any? = null
    private val epoch = UUID.randomUUID()
    private var dialAt = 0L
    private var openedAt = 0L
    private var nextFastRecovery = 0L
    private var replacementDelay: Long? = null

    private var handle: WebSocketHandle? = null
    private var reconnectJob: Job? = null
    private var pingJob: Job? = null
    private var reconnectDelayMs = 1_000L
    private var running = false

    // Callbacks belong to the socket generation that registered them. A dying
    // socket's late close once cancelled its replacement's ping loop and
    // spawned a third connection — network switches turned into thrashing.
    @Volatile private var generation = 0

    // All socket transitions, including timer and transport callbacks, use this monitor.
    // No coroutine suspends under it. A retired generation cannot re-arm a timer.
    @Synchronized fun start(defaultNetwork: Any? = Unit) {
        if (running) return
        running = true
        ready.value = null
        network = defaultNetwork
        if (network != null) open() else waitingForNetwork()
    }

    private fun waitingForNetwork() {
        if (DIAG) record(E.socket_network_wait) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
        }
    }

    @Synchronized fun networkChanged(value: Any?) {
        if (!running || value == network) return
        network = value
        retire()
        reconnectDelayMs = 1000
        if (value == null) return waitingForNetwork()
        if (DIAG) record(E.socket_network_ready) { ref(K.client, this@SignalingClient) }
        open()
    }

    @Synchronized fun wake() {
        if (!running) return
        if (network == null) return waitingForNetwork()
        val state = connectionState.value
        val age = nowMs() - if (state == SignalingConnectionState.CONNECTED) openedAt else dialAt
        // An initial dial is shared for the entire connect budget. A later push
        // must still replace an old half-open socket on a legacy server.
        val joinFor = if (generation == 1 && state == SignalingConnectionState.CONNECTING) CONNECT_TIMEOUT_MS else JOIN_MS
        if (state != SignalingConnectionState.DISCONNECTED && age < joinFor) {
            if (DIAG) record(E.wake_join) {
                ref(K.client, this@SignalingClient)
                num(K.generation, generation)
                choice(K.state, state)
                num(K.durationMs, age)
            }
        } else forceReconnect()
    }

    suspend fun awaitReady(report: () -> Unit): Boolean {
        while (true) {
            ready.first { it != null }
            synchronized(this) {
                if (!running) return false
                if (ready.value == true) {
                    report()
                    return true
                }
            }
        }
    }

    @Synchronized fun stop() {
        if (DIAG) record(E.socket_stop) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            choice(K.state, connectionState.value)
            num(K.count, resendQueue.size)
        }
        running = false
        retire()
        ready.value = false
        resendQueue.clear()
    }

    private fun retire(close: Boolean = true) {
        // Waiting for a retry is not quiet time. Only one continuously open socket counts.
        if (ready.value == true && nowMs() - openedAt >= DISPLACEMENT_QUIET_MS) replacementDelay = null
        val old = handle
        handle = null
        ready.value = null
        _connectionState.value = SignalingConnectionState.DISCONNECTED
        acknowledgements = false
        if (DIAG) heartbeatEnd(this, generation)
        if (DIAG && reconnectJob?.isActive == true) record(E.socket_retry_cancel) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
        }
        reconnectJob?.cancel()
        reconnectJob = null
        receipts?.cancel()
        pingJob?.cancel()
        if (close && old != null) {
            if (DIAG) record(E.socket_closing) {
                ref(K.client, this@SignalingClient)
                ref(K.handle, old)
                num(K.generation, generation)
            }
            old.close()
        }
    }

    @Synchronized fun forceReconnect() {
        if (DIAG) record(E.socket_forced) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            flag(K.running, running)
            choice(K.state, connectionState.value)
        }
        if (!running || network == null) return
        retire()
        open()
    }

    @Synchronized override fun send(message: SignalingMessage): Boolean {
        if (!running) return false
        val reliable = message.type in RESEND_TYPES
        val frame = message.copy(
            deliveryId = if (reliable && acknowledgements) UUID.randomUUID().toString() else null,
        )
        val sent = connectionState.value == SignalingConnectionState.CONNECTED &&
            handle?.send(SignalingJson.encode(frame)) == true
        if (DIAG) record(E.socket_send) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            frame(frame)
            num(K.bytes, SignalingJson.encode(frame).toByteArray().size)
            flag(K.accepted, sent)
        }
        if (reliable && (!sent || acknowledgements)) {
            resendQueue += Pending(frame, nowMs() + TTL_MS)
            if (DIAG) record(E.socket_stash) {
                frame(frame)
                num(K.count, resendQueue.size)
            }
            trimResendQueue()
            if (sent) armReceipts()
        }
        if (!sent && connectionState.value == SignalingConnectionState.CONNECTED) onSendRefused()
        return sent
    }

    private fun trimResendQueue() {
        while (resendQueue.size > MAX_RESEND) {
            val ice = resendQueue.indexOfFirst { it.frame.type == SignalingTypes.ICE_CANDIDATE }
            val evicted = resendQueue.removeAt(ice.coerceAtLeast(0))
            if (DIAG) record(E.socket_evict) { frame(evicted.frame) }
        }
    }

    private fun prune() {
        val now = nowMs()
        resendQueue.removeAll {
            val expired = it.until <= now
            if (DIAG && expired) record(E.delivery_expired) { frame(it.frame) }
            expired
        }
    }

    @Synchronized internal fun acknowledge(frame: SignalingMessage) {
        val id = frame.deliveryId ?: return
        if (!acknowledgements || ready.value != true) return
        val sent = handle?.send(SignalingJson.encode(SignalingMessage("delivery-ack", deliveryId = id))) == true
        if (DIAG) record(E.delivery_ack_sent) { frame(frame); flag(K.accepted, sent) }
        if (!sent) onSendRefused()
    }

    private fun armReceipts() {
        if (receipts?.isActive == true || resendQueue.isEmpty()) return
        val gen = generation
        receipts = scope.launch {
            while (true) {
                delay(500)
                synchronized(this@SignalingClient) {
                    if (gen != generation || !acknowledgements) return@launch
                    prune()
                    if (resendQueue.isEmpty()) {
                        receipts = null
                        return@launch
                    }
                    for (pending in resendQueue.toList()) {
                        if (pending.retries >= 2) continue
                        pending.retries++
                        if (DIAG) record(E.delivery_redelivery) {
                            frame(pending.frame)
                            num(K.attempt, pending.retries)
                        }
                        if (handle?.send(SignalingJson.encode(pending.frame)) != true) {
                            onSendRefused()
                            return@launch
                        }
                    }
                }
            }
        }
    }

    suspend fun reach(peer: String, timeoutMs: Long): ReachResult {
        val pending = CompletableDeferred<ReachResult>()
        val started = traceTime()
        if (DIAG) record(E.reach_query) {
            peer(peer)
            ref(K.query, pending)
            num(K.timeoutMs, timeoutMs)
        }
        synchronized(pendingReach) { pendingReach[peer] = pending }
        var result = ReachResult.FAILED
        try {
            if (send(SignalingMessage(type = SignalingTypes.REACH_QUERY, to = peer))) {
                result = withTimeoutOrNull(timeoutMs) { pending.await() } ?: ReachResult.TIMEOUT
            }
            return result
        } finally {
            synchronized(pendingReach) { pendingReach.remove(peer, pending) }
            if (DIAG) record(E.reach_end) {
                peer(peer)
                ref(K.query, pending)
                since(started)
                flag(K.online, result == ReachResult.ONLINE)
            }
        }
    }

    private fun open() {
        dialAt = nowMs()
        val gen = ++generation
        _connectionState.value = SignalingConnectionState.CONNECTING
        if (DIAG) socketOpening(this, gen)
        val installed = connector.connectInbox(
            generation = "$epoch,$gen",
            url = "$workerUrl/connect/$code",
            bearer = "$code.$deviceToken",
            onOpen = { negotiated ->
                if (DIAG) record(E.socket_open) {
                    ref(K.client, this@SignalingClient)
                    num(K.generation, gen)
                    flag(K.current, gen == generation)
                }
                ifCurrent(gen) { onOpen(negotiated) }
            },
            onText = { text ->
                if (DIAG) record(E.socket_receive) {
                    ref(K.client, this@SignalingClient)
                    num(K.generation, gen)
                    flag(K.current, gen == generation)
                    num(K.bytes, text.toByteArray().size)
                    if (text == PONG) frameType(PONG) else {
                        val decoded = SignalingJson.decode(text)
                        flag(K.decoded, decoded != null)
                        decoded?.let { frame(it) }
                    }
                }
                ifCurrent(gen) { onText(text) }
            },
            onClosed = { closeCode, reason ->
                val current = gen == generation
                ifCurrent(gen) { onClosed(closeCode, reason) }
                if (DIAG) record(E.socket_terminal) {
                    ref(K.client, this@SignalingClient)
                    num(K.generation, gen)
                    flag(K.current, current)
                    num(K.code, closeCode)
                    reason(reason)
                }
                if (DIAG) heartbeatEnd(this, gen)
            },
        )
        if (generation == gen && connectionState.value != SignalingConnectionState.DISCONNECTED) {
            handle = installed
        } else installed.close()
        if (DIAG) record(E.socket_installed) {
            ref(K.client, this@SignalingClient)
            ref(K.handle, handle)
            num(K.generation, gen)
            flag(K.current, gen == generation)
        }
    }

    private inline fun ifCurrent(gen: Int, block: () -> Unit) {
        synchronized(this) {
            if (running && gen == generation && connectionState.value != SignalingConnectionState.DISCONNECTED) block()
        }
    }

    private fun onOpen(negotiated: Boolean) {
        if (connectionState.value != SignalingConnectionState.CONNECTING) return
        acknowledgements = negotiated
        if (DIAG) record(E.socket_negotiated) {
            flag(K.enabled, negotiated)
            num(K.generation, generation)
        }
        if (negotiated) {
            val sent = handle?.send(SignalingJson.encode(SignalingMessage("delivery-ready"))) == true
            if (DIAG) record(E.socket_ready_sent) { flag(K.accepted, sent); num(K.generation, generation) }
            if (!sent) return onSendRefused()
        }
        if (!events.trySend(InboxEvent.Opened).isSuccess) return onSendRefused()
        if (!flushResendQueue()) return
        reconnectDelayMs = 1000
        openedAt = nowMs()
        _connectionState.value = SignalingConnectionState.CONNECTED
        startPinging()
        ready.value = true
    }

    private fun flushResendQueue(): Boolean {
        prune()
        val stashed = resendQueue.toList()
        resendQueue.clear()
        if (DIAG) record(E.socket_resend_batch) {
            num(K.count, stashed.size)
            flag(K.available, handle != null)
        }
        for ((index, item) in stashed.withIndex()) {
            val message = item.frame.copy(deliveryId = if (acknowledgements)
                item.frame.deliveryId ?: UUID.randomUUID().toString() else null)
            val accepted = handle?.send(SignalingJson.encode(message)) == true
            if (DIAG) record(E.socket_resend) {
                ref(K.client, this@SignalingClient)
                num(K.generation, generation)
                frame(message)
                num(K.bytes, SignalingJson.encode(message).toByteArray().size)
                flag(K.accepted, accepted)
                num(K.remaining, stashed.size - index)
            }
            if (!accepted) {
                if (DIAG) record(E.socket_requeue) {
                    num(K.count, stashed.size - index)
                    ref(K.client, this@SignalingClient)
                }
                resendQueue.addAll(stashed.subList(index, stashed.size))
                trimResendQueue()
                onSendRefused()
                return false
            }
            if (acknowledgements) resendQueue.add(item.copy(frame = message, retries = 0))
        }
        if (acknowledgements) armReceipts()
        return true
    }

    private fun startPinging() {
        if (DIAG) record(E.socket_ping_arm) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            num(K.delayMs, PING_INTERVAL_MS)
        }
        pingJob?.cancel()
        val gen = generation
        pingJob = scope.launch {
            while (true) {
                delay(PING_INTERVAL_MS)
                synchronized(this@SignalingClient) {
                    if (gen != generation) return@launch
                    val sent = handle?.send(PING) ?: return@launch
                    if (DIAG) heartbeat(this@SignalingClient, gen, sent)
                    if (!sent) return@launch onSendRefused()
                }
            }
        }
    }

    private fun onText(text: String) {
        // The keepalive answer is the bare string "pong", not JSON.
        if (text == PONG) {
            if (DIAG) heartbeat(this, generation, null)
            return
        }
        val message = SignalingJson.decode(text) ?: return
        if (message.type == SignalingTypes.REACH_REPLY) {
            onReachReply(message)
            return
        }
        if (message.type == "delivery-accepted") {
            if (acknowledgements && message.deliveryId != null) {
                val removed = resendQueue.removeAll { it.frame.deliveryId == message.deliveryId }
                if (DIAG) record(E.delivery_ack_received) { frame(message); flag(K.matched, removed) }
            }
            return
        }
        val frame = if (acknowledgements) message else message.copy(deliveryId = null)
        val emitted = events.trySend(InboxEvent.Received(frame)).isSuccess
        if (DIAG) record(E.socket_handoff) { frame(frame); flag(K.accepted, emitted) }
        // Never acknowledge overflow. Reconnect for replay from a capable server.
        if (!emitted) onSendRefused()
    }

    private fun onReachReply(message: SignalingMessage) {
        val peer = message.from ?: return
        val payload = message.payload ?: return
        val online = (payload["online"] as? JsonPrimitive)?.booleanOrNull ?: return
        val pending = synchronized(pendingReach) { pendingReach[peer] }
        if (DIAG) record(E.reach_reply) {
            frame(message)
            ref(K.query, pending)
        }
        if (pending == null) return
        val result = when {
            online -> ReachResult.ONLINE
            payload["waking"] == JsonPrimitive(true) -> return
            payload["limited"] == JsonPrimitive(true) -> ReachResult.LIMITED
            else -> ReachResult.OFFLINE
        }
        pending.complete(result)
    }

    private fun onClosed(closeCode: Int, reason: String) {
        val established = ready.value == true
        retire(close = false)
        val now = nowMs()
        val superseded = reason == SUPERSEDED_REASON
        val fastEligible = now >= nextFastRecovery && (!superseded || replacementDelay == null)
        val wait = when {
            fastEligible && (established || superseded || closeCode != 1006) -> {
                nextFastRecovery = now + 30_000
                if (superseded) replacementDelay = 1000
                200L
            }
            superseded -> (replacementDelay ?: 1000L).also {
                replacementDelay = (it * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            }
            else -> null
        }
        scheduleReconnect(wait)
    }

    private fun onSendRefused() {
        if (!running || handle == null) return
        if (DIAG) record(E.socket_send_refused) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
        }
        val now = nowMs()
        val fast = ready.value == true && now >= nextFastRecovery
        retire()
        if (fast) {
            nextFastRecovery = now + 30_000
            // A second refusal while flushing must still advance the normal backoff.
            reconnectDelayMs = 2_000
        }
        scheduleReconnect(if (fast) 200 else null)
    }

    private fun scheduleReconnect(overrideMs: Long? = null) {
        if (!running || network == null) {
            if (DIAG) record(E.socket_reconnect_skipped) { num(K.generation, generation) }
            return
        }
        val gen = generation
        val delayMs = overrideMs ?: reconnectDelayMs
        if (overrideMs == null) reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        if (DIAG) record(E.socket_retry_armed) {
            ref(K.client, this@SignalingClient)
            num(K.generation, gen)
            num(K.delayMs, delayMs)
        }
        reconnectJob = scope.launch {
            delay(delayMs)
            synchronized(this@SignalingClient) {
                if (DIAG) record(E.socket_retry_fired) {
                    ref(K.client, this@SignalingClient)
                    flag(K.running, running)
                }
                if (running && network != null && gen == generation && reconnectJob === coroutineContext[Job]) open()
            }
        }
    }

    companion object {
        const val SUPERSEDED_REASON = "superseded"
        const val PING_INTERVAL_MS = 20_000L
        private const val JOIN_MS = 2_000L
        private const val DISPLACEMENT_QUIET_MS = 30_000L
        private const val TTL_MS = 30_000L
        private const val PING = "ping"
        private const val PONG = "pong"
        private const val MAX_RECONNECT_DELAY_MS = 30_000L
        private const val MAX_RESEND = 64
        private val RESEND_TYPES = setOf(
            SignalingTypes.CALL_OFFER,
            SignalingTypes.CALL_RINGING,
            SignalingTypes.CALL_ANSWER,
            SignalingTypes.CALL_REJECT,
            SignalingTypes.ICE_CANDIDATE,
            SignalingTypes.CALL_END,
        )
    }
}
