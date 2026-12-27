package org.jarsi.arkphone.diagnostics

import android.os.SystemClock
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

// The connector is invoked synchronously, including on the FCM thread.
private val dial = ThreadLocal<Long>()
private val serial = AtomicLong()
private val pending = ConcurrentHashMap<Long, Long>()

internal fun socketOpening(owner: Any, generation: Int) {
    val id = serial.incrementAndGet()
    dial.set(id)
    record(E.socket_create) {
        num(K.socket, id)
        ref(K.client, owner)
        num(K.generation, generation)
    }
}

internal fun clockResponse(response: Response, socket: Long? = null) {
    runCatching {
        val header = response.header("X-Ark-Inbox")?.split(',', limit = 2)
        val rtt = (response.receivedResponseAtMillis - response.sentRequestAtMillis).coerceAtLeast(0)
        fun measure(server: Long, precision: Long) {
            val result = sample(response.sentRequestAtMillis, server, rtt, precision)
            record(E.clock_response) {
                num(K.socket, socket)
                (this as Entry).connection(header?.getOrNull(1))
                num(K.http, response.code)
                num(K.sentMs, response.sentRequestAtMillis)
                num(K.receivedMs, response.receivedResponseAtMillis)
                num(K.serverMs, server)
                num(K.precisionMs, precision)
                num(K.rttMs, rtt)
                num(K.offsetMs, result.offsetMs)
                num(K.uncertaintyMs, result.uncertaintyMs)
            }
        }
        response.headers.getDate("Date")?.let { measure(it.time, 1000) }
        header?.firstOrNull()?.toLongOrNull()?.takeIf { it in 1000000000000L..9999999999999L }
            ?.let { measure(it, 1) }
    }
}

/** Observe, then delegate exactly the same callback. In particular do not answer onClosing here. */
internal fun observeSocket(delegate: WebSocketListener): WebSocketListener {
    val id = dial.get()
    dial.remove()
    val start = SystemClock.elapsedRealtime()
    record(E.socket_enqueue) { num(K.socket, id) }
    return object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            record(E.socket_handshake) {
                num(K.socket, id)
                ref(K.transport, webSocket)
                since(start)
                num(K.http, response.code)
            }
            clockResponse(response, id)
            delegate.onOpen(webSocket, response)
        }

        override fun onMessage(webSocket: WebSocket, text: String) = delegate.onMessage(webSocket, text)
        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = delegate.onMessage(webSocket, bytes)

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            record(E.socket_peer_closing) {
                num(K.socket, id)
                num(K.code, code)
                reason(reason)
                since(start)
            }
            deviceSnapshot()
            delegate.onClosing(webSocket, code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            record(E.socket_closed) {
                num(K.socket, id)
                num(K.code, code)
                reason(reason)
                since(start)
            }
            deviceSnapshot()
            delegate.onClosed(webSocket, code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            record(E.socket_failed) {
                num(K.socket, id)
                failure(t)
                since(start)
                num(K.http, response?.code)
            }
            response?.let { clockResponse(it, id) }
            deviceSnapshot()
            delegate.onFailure(webSocket, t, response)
        }
    }
}

internal fun heartbeat(owner: Any, generation: Int, sent: Boolean?) {
    val key = (System.identityHashCode(owner).toLong() shl 32) or generation.toLong()
    val now = traceTime()
    val last = pending.remove(key)
    record(if (sent == null) E.socket_pong else E.socket_ping) {
        ref(K.client, owner)
        num(K.generation, generation)
        num(K.bytes, 4)
        flag(K.accepted, sent)
        if (last != null) {
            num(K.durationMs, now - last)
            flag(K.missed, sent != null)
        }
    }
    if (pending.size > 64) pending.clear()
    if (sent == true) pending[key] = now
}

internal fun heartbeatEnd(owner: Any, generation: Int) {
    val key = (System.identityHashCode(owner).toLong() shl 32) or generation.toLong()
    val last = pending.remove(key) ?: return
    record(E.socket_ping_outstanding) {
        ref(K.client, owner)
        num(K.generation, generation)
        since(last)
    }
}
