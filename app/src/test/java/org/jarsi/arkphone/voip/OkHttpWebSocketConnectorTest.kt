package org.jarsi.arkphone.voip

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OkHttpWebSocketConnectorTest {

    @Test fun onlyExplicitServerConfirmationEnablesReceipts() {
        val socket = java.lang.reflect.Proxy.newProxyInstance(
            okhttp3.WebSocket::class.java.classLoader, arrayOf(okhttp3.WebSocket::class.java),
        ) { _, _, _ -> error("no socket calls") } as okhttp3.WebSocket
        val confirmed = mutableListOf<Boolean>()
        val response = okhttp3.Response.Builder().request(okhttp3.Request.Builder().url("https://example.test/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1).code(101).message("Switching Protocols")
        for (header in listOf(null, "2", "1")) {
            if (header != null) response.header("X-Ark-Delivery", header)
            InboxListener(true, { confirmed += it }, {}, { _, _ -> }).onOpen(socket, response.build())
        }
        assertEquals(listOf(false, false, true), confirmed)
    }

    @Test fun closingAloneTerminatesOnceBeforeTheCloseHandshakeCompletes() {
        var answered = false
        val socket = java.lang.reflect.Proxy.newProxyInstance(
            okhttp3.WebSocket::class.java.classLoader, arrayOf(okhttp3.WebSocket::class.java),
        ) { _, method, _ ->
            check(method.name == "close")
            answered = true
            true
        } as okhttp3.WebSocket
        val events = mutableListOf<Int>()
        val listener = InboxListener(true, {}, {}, { code, _ -> events += code })
        listener.onClosing(socket, 1000, "superseded")
        assertTrue(answered)
        assertEquals(listOf(1000), events)
        listener.onClosed(socket, 1000, "superseded")
        listener.onFailure(socket, java.io.IOException(), null)
        assertEquals(listOf(1000), events)
    }

    @Test
    fun aBearerThatCannotBeAHeaderReportsAFailureInsteadOfThrowing() {
        // A device token with a control character used to escape as an
        // IllegalArgumentException from the request builder and take the
        // whole startup coroutine with it, at every launch.
        val client = OkHttpClient()
        val closed = CountDownLatch(1)
        var closeCode = 0
        val handle = OkHttpWebSocketConnector(client).connect(
            url = "wss://127.0.0.1:1/connect/ARK-E5HU-JVA8",
            bearer = "ARK-E5HU-JVA8.token\ncontrol",
            onOpen = {},
            onText = {},
            onClosed = { code, _ ->
                closeCode = code
                closed.countDown()
            },
        )

        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertEquals(1006, closeCode)
        assertFalse(handle.send("ping"))
        handle.close()
        client.dispatcher.executorService.shutdown()
    }
}
