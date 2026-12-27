package org.jarsi.arkphone.voip

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import org.jarsi.arkphone.diagnostics.*

/** One consumer per identity, surviving all socket generations. The coordinator and
 * the consumer both run on the application scope (Main.immediate). */
internal class InboxReceiver(
    private val owner: SignalingClient,
    private val jobs: CoroutineScope,
    private val now: () -> Long,
    private val current: () -> Boolean,
    private val ringing: () -> Unit,
    private val calls: SendChannel<IncomingArkCall>,
    private val emit: suspend (SignalingMessage) -> Long,
) {
    private var draining = false
    private var began = 0L
    private val batch = mutableListOf<SignalingMessage>()
    private val history = linkedMapOf<String, Long>()
    private val pending = mutableMapOf<String, MutableList<SignalingMessage>>()
    private data class EarlyIce(val key: String, val candidate: String, val until: Long)
    private val earlyIce = ArrayDeque<EarlyIce>()
    private var sequence = 0L

    private fun SignalingMessage.pendingKey(): String? {
        if (type == SignalingTypes.CALL_OFFER) key()?.let { return "offer:$it" }
        return deliveryId?.let { "frame:$it" }
    }

    private fun SignalingMessage.key() = callStamp()?.let { "$from:$it" }
    private fun SignalingMessage.ends() =
        type == SignalingTypes.CALL_END || type == SignalingTypes.CALL_REJECT

    private fun remember(key: String) {
        if (history.size >= 1024) history.remove(history.keys.first())
        history.remove(key)
        history[key] = now() + 60_000
    }

    suspend fun accept(event: InboxEvent) {
        when (event) {
            InboxEvent.Opened -> beginDrain()
            InboxEvent.Drain -> flush()
            is InboxEvent.Received -> receive(event.frame)
        }
    }

    private fun beginDrain() {
        if (DIAG) record(E.drain_begin) {
            ref(K.client, owner)
            flag(K.draining, draining)
            num(K.delayMs, FLUSH_DRAIN_MS)
        }
        if (draining) return
        draining = true
        began = traceTime()
        jobs.launch {
            try {
                delay(FLUSH_DRAIN_MS)
                owner.events.send(InboxEvent.Drain)
            } finally {
                if (DIAG && !isActive) record(E.drain_cancelled) { num(K.count, batch.size) }
            }
        }
    }

    private suspend fun receive(message: SignalingMessage) {
        if (DIAG) record(E.engine_receive) {
            ref(K.client, owner)
            frame(message)
            flag(K.draining, draining)
        }
        val time = now()
        while (history.isNotEmpty() && history.values.first() <= time) history.remove(history.keys.first())
        val key = message.key()
        val offer = message.type == SignalingTypes.CALL_OFFER
        val id = message.deliveryId
        val pendingKey = message.pendingKey()
        val copies = pending[pendingKey]
        if (copies != null) {
            if (DIAG) record(E.delivery_duplicate) { frame(message); flag(K.pending, true) }
            if (copies.size < 64) copies += message
            return
        }
        if ((id != null && "frame:$id" in history) ||
            (offer && key != null && ("end:$key" in history || "offer:$key" in history))
        ) {
            if (DIAG) record(E.delivery_duplicate) { frame(message); flag(K.pending, false) }
            owner.acknowledge(message)
            return
        }
        if (id != null) remember("frame:$id")
        if (pendingKey != null) pending[pendingKey] = mutableListOf(message)
        if (offer && key != null) remember("offer:$key")
        // A candidate RPC may win the race with its own offer. Retain only
        // stamped candidates and only for the lifetime of a queued attempt.
        while (earlyIce.isNotEmpty() && earlyIce.first().until <= time) earlyIce.removeFirst()
        if (key != null && message.type == SignalingTypes.ICE_CANDIDATE &&
            "offer:$key" !in history && "end:$key" !in history
        ) {
            (message.payload?.get("candidate") as? JsonPrimitive)?.content?.let {
                if (earlyIce.size == 64) earlyIce.removeFirst()
                earlyIce.addLast(EarlyIce(key, it, time + 30_000))
            }
        }
        // A live session sees hangup even in the middle of a reconnect flush.
        if (message.ends()) {
            if (key != null) remember("end:$key")
            publish(message, false)
            finish(message)
        }
        if (draining) {
            if (DIAG) record(E.drain_buffer) { frame(message); num(K.count, batch.size + 1) }
            batch += message
            if (batch.size >= 256) flush()
        } else if (!message.ends()) {
            publish(message, false)
            val call = reconcileFlush(listOf(message))
            if (call != null) ring(call, message) else finish(message)
        }
    }

    private suspend fun flush() {
        if (!draining) return
        draining = false
        val frames = batch.toList()
        batch.clear()
        for (message in frames) if (!message.ends()) publish(message, true)
        val call = reconcileFlush(frames)
        val offer = frames.lastOrNull { it.type == SignalingTypes.CALL_OFFER && it.from == call?.fromCode }
        if (DIAG) record(E.drain_done) {
            since(began)
            num(K.count, frames.size)
            flag(K.ringing, call != null)
            peer(call?.fromCode)
            callId(call?.callId)
            ref(K.client, owner)
        }
        for (frame in frames) {
            if (call != null && frame === offer) ring(call, frame)
            else if (!frame.ends()) finish(frame)
        }
    }

    private suspend fun publish(message: SignalingMessage, drain: Boolean) {
        sequence = emit(message)
        if (DIAG) record(if (drain) E.drain_frame else E.engine_dispatch) {
            frame(message)
            num(K.signal, sequence)
            flag(K.accepted, true)
        }
    }

    private fun finish(message: SignalingMessage) {
        val copies = pending.remove(message.pendingKey())
        for (copy in copies ?: listOf(message)) owner.acknowledge(copy)
    }

    private suspend fun ring(candidate: IncomingArkCall, frame: SignalingMessage) {
        val key = frame.key()
        val early = earlyIce.filter { it.key == key }.map { it.candidate }
        earlyIce.removeAll { it.key == key }
        val call = candidate.copy(sinceSeq = sequence, iceCandidates = early + candidate.iceCandidates)
        call.stillCurrent = { current() && "end:${frame.key()}" !in history }
        call.handled = { finish(frame) }
        call.ringing = { if (current()) ringing() }
        calls.send(call)
        if (DIAG) record(E.engine_ring) {
            peer(call.fromCode)
            callId(call.callId)
            flag(K.accepted, true)
        }
    }
}
