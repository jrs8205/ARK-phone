package org.jarsi.arkphone.voip

import org.jarsi.arkphone.diagnostics.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Real connector: OkHttp WebSocket with the per-device bearer. */
class OkHttpWebSocketConnector(
    private val client: OkHttpClient,
) : WebSocketConnector {

    override fun connect(
        url: String,
        bearer: String,
        onOpen: () -> Unit,
        onText: (String) -> Unit,
        onClosed: (code: Int, reason: String) -> Unit,
    ): WebSocketHandle {
        val request = try {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $bearer")
                .build()
        } catch (e: IllegalArgumentException) {
            // A bearer OkHttp cannot put in a header (a stored token with a
            // control character) is a failed connect, not a crash of the
            // startup coroutine; reported on a dispatcher thread like any
            // other transport failure.
            if (DIAG) record(E.socket_invalid_request) { failure(e) }
            client.dispatcher.executorService.execute { onClosed(FAILURE_CLOSE, e.message.orEmpty()) }
            return DeadHandle
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = onOpen()
            override fun onMessage(webSocket: WebSocket, text: String) = onText(text)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
                onClosed(code, reason)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                onClosed(FAILURE_CLOSE, t.message.orEmpty())
        }
        if (DIAG) record(E.socket_dispatch) {
            num(K.queued, client.dispatcher.queuedCallsCount())
            num(K.runningCalls, client.dispatcher.runningCallsCount())
        }
        val socket = client.newWebSocket(request, if (DIAG) observeSocket(listener) else listener)
        if (DIAG) record(E.socket_submitted) {
            ref(K.transport, socket)
            num(K.queued, client.dispatcher.queuedCallsCount())
        }
        return object : WebSocketHandle {
            override fun send(text: String): Boolean = socket.send(text)
            override fun close() {
                val accepted = socket.close(NORMAL_CLOSE, null)
                if (DIAG) record(E.socket_local_close) {
                    ref(K.transport, socket)
                    num(K.code, NORMAL_CLOSE)
                    flag(K.accepted, accepted)
                }
            }
        }
    }

    private object DeadHandle : WebSocketHandle {
        override fun send(text: String): Boolean = false
        override fun close() = Unit
    }

    private companion object {
        const val NORMAL_CLOSE = 1000
        // A transport failure is never a "superseded" close, so it must not
        // collide with the reason the client uses to suppress reconnects.
        const val FAILURE_CLOSE = 1006
    }
}
