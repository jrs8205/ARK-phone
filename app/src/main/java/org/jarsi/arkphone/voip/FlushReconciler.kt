package org.jarsi.arkphone.voip

import org.jarsi.arkphone.diagnostics.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal fun SignalingMessage.callStamp(): String? =
    (payload?.get("callId") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

/** One signaling frame with its emission order stamped on. */
data class StampedSignal(val seq: Long, val message: SignalingMessage)

/**
 * A call that should ring on this device. [sinceSeq] is the signal-stream
 * position of this call's offer: the session it creates replays only frames
 * newer than that, so it hears the gap between ring and subscribe without
 * ever replaying another call's leftovers.
 */
data class IncomingArkCall(
    val fromCode: String,
    val offerSdp: String,
    val iceCandidates: List<String> = emptyList(),
    val sinceSeq: Long = 0L,
    /** The caller's stamp for this attempt; null from an older build. */
    val callId: String? = null,
    val technicalEnds: Boolean = false,
) {
    // Set only by the inbox after reconciliation. Neither hook belongs on the wire.
    internal var stillCurrent: () -> Boolean = { true }
    internal var handled: () -> Unit = {}
    internal var ringing: () -> Unit = {}
}

/**
 * The inbox flushes every message queued for this account in the last 30 s,
 * oldest first, from every caller. The burst can therefore contain a complete
 * stale attempt, several callers, or an offer already followed by its end.
 * Reduce it to at most one call before ringing: the newest offer that has not
 * been cancelled by a later end or reject from the same peer, together with
 * the candidates that peer trickled after it — they were emitted before the
 * ringing session existed, so the seed is their only way in.
 */
fun reconcileFlush(messages: List<SignalingMessage>): IncomingArkCall? {
    val live = LinkedHashMap<String, IncomingArkCall>()
    val candidates = HashMap<String, MutableList<String>>()
    for (message in messages) {
        // `from` is server-attested; a frame without one is not a real call.
        val from = message.from ?: continue
        val stamp = message.callStamp()
        if (message.payload?.containsKey("callId") == true && stamp == null) {
            if (DIAG) record(E.drain_invalid_stamp) { frame(message) }
            continue
        }
        when (message.type) {
            SignalingTypes.CALL_OFFER -> {
                val sdp = (message.payload?.get("sdp") as? JsonPrimitive)?.content
                if (sdp == null) {
                    if (DIAG) record(E.drain_missing_offer) { frame(message) }
                    continue
                }
                if (DIAG) record(E.drain_offer) {
                    frame(message)
                    flag(K.pending, live.containsKey(from))
                }
                live.remove(from)
                live[from] = IncomingArkCall(
                    from, sdp, callId = stamp,
                    technicalEnds = stamp != null && message.payload["technicalEnds"] == JsonPrimitive(true),
                )
                candidates.remove(from)
            }
            SignalingTypes.CALL_END, SignalingTypes.CALL_REJECT -> {
                // A cancel lands only on its own attempt: the caller's resend
                // queue can flush an earlier attempt's end after the live
                // offer, and both carry stamps that prove the mismatch. An
                // unstamped side (an older build) still cancels.
                val offerStamp = live[from]?.callId
                if (message.type == SignalingTypes.CALL_END &&
                    message.payload?.get("reason") == JsonPrimitive(MICROPHONE_FAILED) &&
                    (stamp == null || stamp != offerStamp)
                ) {
                    if (DIAG) record(E.drain_ignore_technical) { frame(message) }
                    continue
                }
                if (stamp == null || offerStamp == null || stamp == offerStamp) {
                    if (DIAG) record(E.drain_cancel) {
                        frame(message)
                        flag(K.pending, live.containsKey(from))
                    }
                    live.remove(from)
                    candidates.remove(from)
                } else if (DIAG) record(E.drain_ignore_end) { frame(message) }
            }
            SignalingTypes.ICE_CANDIDATE -> {
                val candidate =
                    (message.payload?.get("candidate") as? JsonPrimitive)?.content ?: continue
                // Same stamp rule as the cancels: an earlier attempt's late
                // candidates can trail the live offer in the flush, and
                // seeding them would poison the new session's ICE.
                val offerStamp = live[from]?.callId
                val sameAttempt = stamp == null || offerStamp == null || stamp == offerStamp
                if (live.containsKey(from) && sameAttempt) {
                    candidates.getOrPut(from) { mutableListOf() }.add(candidate)
                }
            }
            else -> Unit
        }
    }
    val newest = live.entries.lastOrNull() ?: return null
    if (DIAG) record(E.drain_choose) {
        peer(newest.key)
        callId(newest.value.callId)
        num(K.count, live.size)
    }
    return newest.value.copy(iceCandidates = candidates[newest.key].orEmpty())
}
