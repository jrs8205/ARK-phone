package org.jarsi.arkphone.voip

import app.cash.turbine.test
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jarsi.arkphone.data.ArkIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class VoipEngineTest {

    private class StubHandle : WebSocketHandle {
        val sent = mutableListOf<String>()
        override fun send(text: String): Boolean { sent += text; return true }
        override fun close() = Unit
    }

    private class EngineConnector : WebSocketConnector {
        val handles = mutableListOf<StubHandle>()
        var lastOnOpen: (() -> Unit)? = null
        var lastOnText: ((String) -> Unit)? = null
        override fun connect(
            url: String,
            bearer: String,
            onOpen: () -> Unit,
            onText: (String) -> Unit,
            onClosed: (Int, String) -> Unit,
        ): WebSocketHandle {
            lastOnOpen = onOpen
            lastOnText = onText
            return StubHandle().also { handles += it }
        }
        fun opens() = lastOnOpen!!()
        fun serverSends(message: SignalingMessage) = lastOnText!!(SignalingJson.encode(message))
    }

    private fun engine(
        connector: EngineConnector,
        scope: CoroutineScope,
        identity: ArkIdentity? = ArkIdentity("ARK-AAAA-AAAA", "A", "tok"),
    ) = VoipEngine(
        identityRepository = TestArkIdentityRepository(identity),
        connector = connector,
        config = VoipConfig("https://w"),
        scope = scope,
    )

    private fun offer(from: String, sdp: String) = SignalingMessage(
        type = SignalingTypes.CALL_OFFER,
        from = from,
        payload = buildJsonObject { put("sdp", sdp) },
    )

    @Test
    fun anUnregisteredDeviceNeverOpensASocket() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope, identity = null)
        assertFalse(engine.connect())
        assertTrue(connector.handles.isEmpty())
    }

    @Test
    fun connectOpensTheInboxOnceHoweverOftenItIsCalled() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        val first = async { engine.connect() }
        runCurrent()
        connector.opens()
        assertTrue(first.await())
        assertTrue(engine.connect())
        assertEquals(1, connector.handles.size)
    }

    @Test
    fun theFlushIsDrainedBeforeAnythingRings() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        engine.incomingCalls.test {
            val connecting = async { engine.connect() }
            runCurrent()
            connector.opens()
            connecting.await()
            connector.serverSends(offer("ARK-BBBB-BBBB", "v=0 b"))
            connector.serverSends(
                SignalingMessage(type = SignalingTypes.CALL_END, from = "ARK-BBBB-BBBB"),
            )
            connector.serverSends(offer("ARK-CCCC-CCCC", "v=0 c"))
            expectNoEvents()
            advanceTimeBy(FLUSH_DRAIN_MS + 100)
            runCurrent()
            val call = awaitItem()
            assertEquals("ARK-CCCC-CCCC", call.fromCode)
            assertEquals("v=0 c", call.offerSdp)
        }
    }

    @Test
    fun aDroppedClientsDrainCannotRingTheReplacementEarly() = runTest {
        // A backup restore replaces the client mid-drain. The old drain's
        // deadline must not flush the new client's buffer before its own
        // reconciliation window has closed (a buffered call-end could follow).
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        engine.incomingCalls.test {
            val first = async { engine.connect() }
            runCurrent()
            connector.opens()
            first.await()
            advanceTimeBy(FLUSH_DRAIN_MS - 200)
            engine.dropClient()
            val second = async { engine.connect() }
            runCurrent()
            connector.opens()
            second.await()
            connector.serverSends(offer("ARK-BBBB-BBBB", "v=0 b"))
            advanceTimeBy(300)
            runCurrent()
            expectNoEvents()
            advanceTimeBy(FLUSH_DRAIN_MS)
            runCurrent()
            assertEquals("ARK-BBBB-BBBB", awaitItem().fromCode)
        }
    }

    @Test
    fun anOfferArrivingAfterTheDrainRingsStraightAway() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        val connecting = async { engine.connect() }
        runCurrent()
        connector.opens()
        connecting.await()
        advanceTimeBy(FLUSH_DRAIN_MS + 100)
        runCurrent()
        engine.incomingCalls.test {
            connector.serverSends(offer("ARK-BBBB-BBBB", "v=0 late"))
            val call = awaitItem()
            assertEquals("ARK-BBBB-BBBB", call.fromCode)
            assertEquals("v=0 late", call.offerSdp)
        }
    }

    @Test
    fun framesEmittedBeforeTheSessionSubscribesAreReplayedToIt() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        val connecting = async { engine.connect() }
        runCurrent()
        connector.opens()
        connecting.await()
        advanceTimeBy(FLUSH_DRAIN_MS + 100)
        runCurrent()
        engine.incomingCalls.test {
            connector.serverSends(offer("ARK-BBBB-BBBB", "v=0"))
            val call = awaitItem()
            // A candidate lands BEFORE anything subscribes with the call's
            // horizon — the ring-to-session gap this replay exists for.
            connector.serverSends(
                SignalingMessage(
                    type = SignalingTypes.ICE_CANDIDATE,
                    from = "ARK-BBBB-BBBB",
                    payload = buildJsonObject { put("candidate", "late-c") },
                ),
            )
            runCurrent()
            val signaling = EngineSignaling(engine, call.sinceSeq)
            signaling.incoming.test {
                assertEquals(SignalingTypes.ICE_CANDIDATE, awaitItem().type)
            }
        }
    }

    @Test
    fun aWakeJoinsTheSocketThatJustOpened() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        val connecting = async { engine.connect() }
        runCurrent()
        connector.opens()
        connecting.await()
        // The worker only wakes us when it no longer trusts our socket, and
        // only a NEW connection flushes the queued offer.
        val wake = async { engine.awaitWake() }
        runCurrent()
        assertEquals(1, connector.handles.size)
        advanceTimeBy(WAKE_OFFER_WINDOW_MS + WAKE_RING_MARGIN_MS + 100)
        runCurrent()
        assertTrue(wake.isCompleted)
    }

    @Test
    fun reachReportsAPeerThatAnswersOnline() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        val connecting = async { engine.connect() }
        runCurrent()
        connector.opens()
        connecting.await()
        advanceTimeBy(FLUSH_DRAIN_MS + 100)
        runCurrent()
        val reachable = async { engine.reach("ARK-BBBB-BBBB", 4_000) }
        runCurrent()
        connector.serverSends(
            SignalingMessage(
                type = SignalingTypes.REACH_REPLY,
                from = "ARK-BBBB-BBBB",
                payload = buildJsonObject { put("online", true) },
            ),
        )
        assertEquals(ReachResult.ONLINE, reachable.await())
    }

    @Test
    fun reachWithoutALocalAccountReportsFailure() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope, identity = null)
        assertEquals(ReachResult.FAILED, engine.reach("ARK-BBBB-BBBB", 4_000))
    }

    @Test
    fun reachIsBoundedByItsOwnTimeoutEvenWhenConnectStalls() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        // The handshake never completes: the promise to the caller is one
        // bounded wait, not the connect timeout stacked in front of it.
        val reachable = async { engine.reach("ARK-BBBB-BBBB", 5_000) }
        runCurrent()
        advanceTimeBy(5_100)
        runCurrent()
        assertTrue(reachable.isCompleted)
        assertEquals(ReachResult.TIMEOUT, reachable.await())
    }

    @Test
    fun aHandoffWithoutAnAdmittedRingDoesNotReleaseTheWake() = runTest {
        // A reach-query wake: the flush is empty, the offer follows the reach
        // reply a second or two later. Dropping the wake lock after the drain
        // left the offer unprocessed on a dozing phone (2026-09-21 16:12).
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        val wake = async { engine.awaitWake() }
        runCurrent()
        connector.opens()
        advanceTimeBy(FLUSH_DRAIN_MS + 600)
        runCurrent()
        assertFalse(wake.isCompleted)
        connector.serverSends(offer("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        assertFalse(wake.isCompleted)
        advanceTimeBy(WAKE_RING_MARGIN_MS + 1)
        runCurrent()
        assertFalse(wake.isCompleted)
        advanceTimeBy(WAKE_OFFER_WINDOW_MS)
        runCurrent()
        assertTrue(wake.isCompleted)
    }

    @Test
    fun awaitWakeReleasesWhenNoOfferArrivesInsideTheWindow() = runTest {
        val connector = EngineConnector()
        val engine = engine(connector, backgroundScope)
        val wake = async { engine.awaitWake() }
        runCurrent()
        connector.opens()
        advanceTimeBy(WAKE_OFFER_WINDOW_MS - 1)
        runCurrent()
        assertFalse(wake.isCompleted)
        advanceTimeBy(WAKE_RING_MARGIN_MS + 2)
        runCurrent()
        assertTrue(wake.isCompleted)
    }
}
