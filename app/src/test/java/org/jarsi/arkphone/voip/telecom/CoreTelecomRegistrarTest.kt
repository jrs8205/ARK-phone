package org.jarsi.arkphone.voip.telecom

import android.telecom.DisconnectCause
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.util.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Telecom reserves its slot before issuing the control. Cancelling addCall cannot free it. */
internal class DelayedTelecom {
    val firstControl = CompletableDeferred<Unit>()
    val disconnectReply = CompletableDeferred<Unit>()
    val events = mutableListOf<String>()
    lateinit var answerFirst: suspend (Int) -> Unit
    lateinit var endFirst: suspend (DisconnectCause) -> Unit
    private var reserved = false
    private var attempts = 0

    fun registrar(scope: CoroutineScope) = CoreTelecomRegistrar(scope, {}, addCall)

    private val addCall = TelecomAddCall { _, answer, disconnect, _, _, ready ->
        val attempt = ++attempts
        events += "add $attempt"
        check(!reserved) { "Telecom still has a ringing call" }
        reserved = true
        try {
            if (attempt == 1) {
                answerFirst = answer
                endFirst = disconnect
                firstControl.await()
            }
            val context = currentCoroutineContext()
            val control = object : CallControlScope {
                override val coroutineContext = context
                override val currentCallEndpoint = emptyFlow<CallEndpointCompat>()
                override val availableEndpoints = emptyFlow<List<CallEndpointCompat>>()
                override val isMuted = emptyFlow<Boolean>()
                override fun getCallId() = error("unused")
                override suspend fun setActive() = error("unused")
                override suspend fun setInactive() = error("unused")
                override suspend fun answer(callType: Int) = error("unexpected answer")
                override suspend fun requestEndpointChange(endpoint: CallEndpointCompat) = error("unexpected route")

                override suspend fun disconnect(disconnectCause: DisconnectCause): CallControlResult {
                    assertEquals(DisconnectCause.LOCAL, disconnectCause.code)
                    events += "disconnect $attempt"
                    disconnectReply.await()
                    reserved = false
                    return CallControlResult.Success()
                }
            }
            ready(control)
            awaitCancellation()
        } finally {
            events += "end $attempt"
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CoreTelecomRegistrarTest {
    private val platform = DelayedTelecom()
    private val callbacks = mutableListOf<String>()

    private fun VoipTelecom.incoming(id: String) {
        val handle = VoipCallHandle(id, "123", null, VoipCallDirection.INCOMING, object : VoipCallActions {
            override fun answer() = Unit
            override fun reject() = Unit
            override fun hangUp() = Unit
        }, Clock { 0L })
        assertTrue(add(handle,
            onReady = { callbacks += "ready $id" },
            onSystemAnswer = { callbacks += "answer $id"; true },
            onSystemDisconnect = { callbacks += "disconnect $id" },
            onRoutes = { callbacks += "route $id" },
            onFailed = { callbacks += "failed $id" },
        ))
    }

    @Test fun removeDuringRegistrationDisconnectsLateControlBeforeTheNextAdd() = runTest {
        val registrar = platform.registrar(backgroundScope)
        registrar.incoming("first")
        runCurrent()
        registrar.remove("first") { callbacks += "released first" }
        registrar.incoming("second")
        runCurrent()
        platform.firstControl.complete(Unit)
        runCurrent()
        assertEquals(listOf("add 1", "disconnect 1"), platform.events)
        assertTrue(callbacks.isEmpty())

        platform.endFirst(DisconnectCause(DisconnectCause.REMOTE))
        try {
            platform.answerFirst(1)
        } catch (_: CancellationException) {
            // A stale answer may be declined like any other failed system answer.
        }
        platform.disconnectReply.complete(Unit)
        runCurrent()
        assertEquals(listOf("add 1", "disconnect 1", "end 1", "add 2"), platform.events)
        assertEquals(listOf("released first", "ready second"), callbacks)
        registrar.remove("second") { callbacks += "released second" }
        runCurrent()
        assertEquals(1, platform.events.count { it == "disconnect 2" })
        assertEquals("released second", callbacks.last())
    }

    @Test fun removalBoundsARegistrationThatNeverReturns() = runTest {
        val registrar = platform.registrar(backgroundScope)
        registrar.incoming("first")
        runCurrent()
        registrar.remove("first") { callbacks += "released" }
        advanceTimeBy(5000)
        assertTrue(callbacks.isEmpty())
        runCurrent()
        assertEquals(listOf("add 1", "end 1"), platform.events)
        assertEquals(listOf("released"), callbacks)
        platform.firstControl.complete(Unit)
        runCurrent()
        assertEquals(listOf("released"), callbacks)
    }
}
