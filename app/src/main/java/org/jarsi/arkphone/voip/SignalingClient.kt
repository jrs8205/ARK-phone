package org.jarsi.arkphone.voip

import org.jarsi.arkphone.diagnostics.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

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
}

interface WebSocketHandle {
    fun send(text: String): Boolean
    fun close()
}

enum class SignalingConnectionState { DISCONNECTED, CONNECTING, CONNECTED }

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
) : CallSignaling {
    private val _connectionState = MutableStateFlow(SignalingConnectionState.DISCONNECTED)
    val connectionState: StateFlow<SignalingConnectionState> = _connectionState.asStateFlow()

    private val _incoming = MutableSharedFlow<SignalingMessage>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<SignalingMessage> = _incoming.asSharedFlow()

    private val pendingReach = mutableMapOf<String, CompletableDeferred<Boolean>>()

    // Frames refused by a dying socket, replayed on the next one: a lost
    // call-answer strands the caller, a lost call-end strands the peer. The
    // protocol tolerates the duplicates a retry can produce.
    private val resendQueue = ArrayDeque<SignalingMessage>()

    private var handle: WebSocketHandle? = null
    private var reconnectJob: Job? = null
    private var pingJob: Job? = null
    private var reconnectDelayMs = 1_000L
    private var running = false

    // Callbacks belong to the socket generation that registered them. A dying
    // socket's late close once cancelled its replacement's ping loop and
    // spawned a third connection — network switches turned into thrashing.
    private var generation = 0

    fun start() {
        if (running) return
        running = true
        open()
    }

    fun stop() {
        if (DIAG) record(E.socket_stop) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            choice(K.state, connectionState.value)
            num(K.count, synchronized(resendQueue) { resendQueue.size })
        }
        if (DIAG) heartbeatEnd(this, generation)
        running = false
        generation++
        if (DIAG && reconnectJob?.isActive == true) record(E.socket_retry_cancel) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
        }
        reconnectJob?.cancel()
        reconnectJob = null
        pingJob?.cancel()
        pingJob = null
        if (DIAG) record(E.socket_closing) {
            ref(K.client, this@SignalingClient)
            ref(K.handle, handle)
            num(K.generation, generation)
        }
        handle?.close()
        handle = null
        // The stash belongs to this run's calls; a later start() must not
        // open by replaying frames for calls that are long dead.
        synchronized(resendQueue) { resendQueue.clear() }
        _connectionState.value = SignalingConnectionState.DISCONNECTED
    }

    /**
     * Drops the current socket and dials a fresh one at once. The wake path
     * uses this: an FCM wake means the worker no longer trusts our socket,
     * and only a NEW connection flushes the queued offer — a cached
     * CONNECTED state must not be believed then.
     */
    fun forceReconnect() {
        if (DIAG) record(E.socket_forced) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            flag(K.running, running)
            choice(K.state, connectionState.value)
        }
        if (!running) return
        if (DIAG) heartbeatEnd(this, generation)
        pingJob?.cancel()
        if (DIAG && reconnectJob?.isActive == true) record(E.socket_retry_cancel) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
        }
        reconnectJob?.cancel()
        if (DIAG) record(E.socket_closing) {
            ref(K.client, this@SignalingClient)
            ref(K.handle, handle)
            num(K.generation, generation)
        }
        handle?.close()
        handle = null
        _connectionState.value = SignalingConnectionState.DISCONNECTED
        open()
    }

    /** False when the frame could not be handed to a live socket. */
    override fun send(message: SignalingMessage): Boolean {
        val sent = handle?.send(SignalingJson.encode(message)) ?: false
        if (DIAG) record(E.socket_send) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            frame(message)
            num(K.bytes, SignalingJson.encode(message).toByteArray().size)
            flag(K.accepted, sent)
        }
        if (!sent) {
            stashForResend(message)
            onSendRefused()
        }
        return sent
    }

    private fun stashForResend(message: SignalingMessage) {
        if (message.type !in RESEND_TYPES) return
        synchronized(resendQueue) {
            resendQueue += message
            if (DIAG) record(E.socket_stash) {
                frame(message)
                num(K.count, resendQueue.size)
            }
            trimResendQueue()
        }
    }

    /**
     * Guarded by the resendQueue lock. The cap must not eat an offer,
     * answer, reject or end — losing one kills the call, while a lost
     * candidate merely degrades it. Candidates go first, oldest first.
     */
    private fun trimResendQueue() {
        while (resendQueue.size > MAX_RESEND) {
            val ice = resendQueue.indexOfFirst { it.type == SignalingTypes.ICE_CANDIDATE }
            if (DIAG) record(E.socket_evict) { frame(resendQueue[ice.coerceAtLeast(0)]) }
            if (ice >= 0) resendQueue.removeAt(ice) else resendQueue.removeFirst()
        }
    }

    /**
     * The routing pre-check. Returns true only on `online: true`, which is
     * terminal; a `waking` reply is not an answer, so the query keeps waiting
     * until [timeoutMs]. A reply for a peer with no pending query is ignored.
     */
    suspend fun reach(peer: String, timeoutMs: Long): Boolean {
        val pending = CompletableDeferred<Boolean>()
        val started = traceTime()
        if (DIAG) record(E.reach_query) {
            peer(peer)
            ref(K.query, pending)
            num(K.timeoutMs, timeoutMs)
        }
        synchronized(pendingReach) { pendingReach[peer] = pending }
        try {
            if (!send(SignalingMessage(type = SignalingTypes.REACH_QUERY, to = peer))) return false
            return withTimeoutOrNull(timeoutMs) { pending.await() } ?: false
        } finally {
            if (DIAG) record(E.reach_end) {
                peer(peer)
                ref(K.query, pending)
                since(started)
                flag(K.online, pending.isCompleted)
            }
            synchronized(pendingReach) { pendingReach.remove(peer) }
        }
    }

    private fun open() {
        val gen = ++generation
        _connectionState.value = SignalingConnectionState.CONNECTING
        if (DIAG) socketOpening(this, gen)
        handle = connector.connect(
            url = "$workerUrl/connect/$code",
            bearer = "$code.$deviceToken",
            onOpen = {
                if (DIAG) record(E.socket_open) {
                    ref(K.client, this@SignalingClient)
                    num(K.generation, gen)
                    flag(K.current, gen == generation)
                }
                ifCurrent(gen) { onOpen() }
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
                if (DIAG) record(E.socket_terminal) {
                    ref(K.client, this@SignalingClient)
                    num(K.generation, gen)
                    flag(K.current, gen == generation)
                    num(K.code, closeCode)
                    reason(reason)
                }
                if (DIAG) heartbeatEnd(this, gen)
                ifCurrent(gen) { onClosed(closeCode, reason) }
            },
        )
        if (DIAG) record(E.socket_installed) {
            ref(K.client, this@SignalingClient)
            ref(K.handle, handle)
            num(K.generation, gen)
            flag(K.current, gen == generation)
        }
    }

    private inline fun ifCurrent(gen: Int, block: () -> Unit) {
        if (gen == generation) block()
    }

    private fun onOpen() {
        _connectionState.value = SignalingConnectionState.CONNECTED
        startPinging()
        // The backoff resets only once the socket proves it can carry a
        // frame: a handshake that accepts but refuses the flush used to
        // reset to one second and redial a broken worker forever.
        if (flushResendQueue()) reconnectDelayMs = 1_000L
    }

    /** False when the socket refused mid-flush and was dropped. */
    private fun flushResendQueue(): Boolean {
        val stashed = synchronized(resendQueue) {
            val copy = resendQueue.toList()
            resendQueue.clear()
            copy
        }
        if (DIAG) record(E.socket_resend_batch) {
            num(K.count, stashed.size)
            flag(K.available, handle != null)
        }
        val current = handle ?: return false
        for ((index, message) in stashed.withIndex()) {
            val accepted = current.send(SignalingJson.encode(message))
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
                // The replacement socket refused too. Everything unsent goes
                // back in line — ahead of anything stashed meanwhile, it is
                // older — and the socket is dropped like any refused send.
                synchronized(resendQueue) {
                    resendQueue.addAll(0, stashed.subList(index, stashed.size))
                    trimResendQueue()
                }
                onSendRefused()
                return false
            }
        }
        return true
    }

    /**
     * The socket's proof of life: the worker counts a socket silent for 45 s
     * as a zombie and stops trusting it with calls, so pings must keep
     * flowing for as long as the socket claims to be open. A refused ping
     * doubles as the half-dead-socket probe.
     */
    private fun startPinging() {
        if (DIAG) record(E.socket_ping_arm) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            num(K.delayMs, PING_INTERVAL_MS)
        }
        pingJob?.cancel()
        pingJob = scope.launch {
            while (true) {
                delay(PING_INTERVAL_MS)
                val current = handle ?: return@launch
                val sent = current.send(PING)
                if (DIAG) heartbeat(this@SignalingClient, generation, sent)
                if (!sent) {
                    onSendRefused()
                    return@launch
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
        val emitted = _incoming.tryEmit(message)
        if (DIAG) record(E.socket_handoff) {
            frame(message)
            flag(K.accepted, emitted)
            num(K.listeners, _incoming.subscriptionCount.value)
        }
    }

    private fun onReachReply(message: SignalingMessage) {
        val peer = message.from ?: return
        val online = message.payload?.get("online")?.jsonPrimitive?.booleanOrNull ?: return
        if (DIAG) record(E.reach_reply) {
            frame(message)
            ref(K.query, synchronized(pendingReach) { pendingReach[peer] })
        }
        if (!online) return
        synchronized(pendingReach) { pendingReach[peer] }?.complete(true)
    }

    private fun onClosed(closeCode: Int, reason: String) {
        pingJob?.cancel()
        // A 1000/"superseded" close means this device opened a newer socket.
        // Reconnecting here would supersede the socket that just replaced this
        // one, and the loop would repeat forever.
        if (closeCode == NORMAL_CLOSE && reason == SUPERSEDED_REASON) {
            if (DIAG) record(E.socket_reconnect_skipped) {
                reason(reason)
                num(K.generation, generation)
            }
            return
        }
        if (!running) return
        handle = null
        _connectionState.value = SignalingConnectionState.DISCONNECTED
        scheduleReconnect()
    }

    /** A send into a half-dead socket is silently lost, so drop and reopen. */
    private fun onSendRefused() {
        if (!running) return
        val lost = handle ?: return
        pingJob?.cancel()
        if (DIAG) record(E.socket_send_refused) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
        }
        if (DIAG) heartbeatEnd(this, generation)
        lost.close()
        handle = null
        _connectionState.value = SignalingConnectionState.DISCONNECTED
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (DIAG && reconnectJob?.isActive == true) record(E.socket_retry_cancel) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
        }
        reconnectJob?.cancel()
        val delayMs = reconnectDelayMs
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        if (DIAG) record(E.socket_retry_armed) {
            ref(K.client, this@SignalingClient)
            num(K.generation, generation)
            num(K.delayMs, delayMs)
        }
        reconnectJob = scope.launch {
            delay(delayMs)
            if (DIAG) record(E.socket_retry_fired) {
                ref(K.client, this@SignalingClient)
                flag(K.running, running)
            }
            if (running) open()
        }
    }

    companion object {
        const val SUPERSEDED_REASON = "superseded"
        const val PING_INTERVAL_MS = 20_000L
        private const val NORMAL_CLOSE = 1000
        private const val PING = "ping"
        private const val PONG = "pong"
        private const val MAX_RECONNECT_DELAY_MS = 30_000L
        private const val MAX_RESEND = 32
        private val RESEND_TYPES = setOf(
            SignalingTypes.CALL_OFFER,
            SignalingTypes.CALL_ANSWER,
            SignalingTypes.CALL_REJECT,
            SignalingTypes.ICE_CANDIDATE,
            SignalingTypes.CALL_END,
        )
    }
}
