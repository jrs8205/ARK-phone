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
    ): WebSocketHandle = connectInbox(url, bearer, "", { onOpen() }, onText, onClosed)

    override fun connectInbox(
        url: String,
        bearer: String,
        generation: String,
        onOpen: (Boolean) -> Unit,
        onText: (String) -> Unit,
        onClosed: (Int, String) -> Unit,
    ): WebSocketHandle {
        val request = try {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $bearer")
                .apply { if (generation.isNotEmpty()) header(DELIVERY, "1,$generation") }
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
        val listener = InboxListener(generation.isNotEmpty(), onOpen, onText, onClosed)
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
}

private const val DELIVERY = "X-Ark-Delivery"
private const val NORMAL_CLOSE = 1000
private const val FAILURE_CLOSE = 1006

internal class InboxListener(
    private val requested: Boolean,
    private val opened: (Boolean) -> Unit,
    private val received: (String) -> Unit,
    private val terminated: (Int, String) -> Unit,
) : WebSocketListener() {
    private val terminal = java.util.concurrent.atomic.AtomicBoolean()
    private fun finish(code: Int, reason: String) {
        if (terminal.compareAndSet(false, true)) terminated(code, reason)
    }

    override fun onOpen(webSocket: WebSocket, response: Response) =
        opened(requested && response.header(DELIVERY) == "1")

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        finish(code, reason)
        webSocket.close(NORMAL_CLOSE, null)
    }
    override fun onMessage(webSocket: WebSocket, text: String) = received(text)
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
        finish(code, reason)
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
        finish(FAILURE_CLOSE, t.message.orEmpty())
}
