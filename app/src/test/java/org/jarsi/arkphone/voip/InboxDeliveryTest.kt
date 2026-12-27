package org.jarsi.arkphone.voip

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.jarsi.arkphone.data.ArkIdentity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

internal class DeliverySocket : WebSocketConnector, InboxNetwork {
    val sent = mutableListOf<SignalingMessage>()
    val generations = mutableListOf<String>()
    lateinit var network: (Any?) -> Unit
    lateinit var open: (Boolean) -> Unit
    lateinit var text: (String) -> Unit
    lateinit var close: (Int, String) -> Unit
    var initial: Any? = "wifi"
    var time = 0L
    override fun nowMs() = time
    override fun observe(listener: (Any?) -> Unit) {
        network = listener
        listener(initial)
    }

    override fun connect(url: String, bearer: String, onOpen: () -> Unit, onText: (String) -> Unit,
        onClosed: (Int, String) -> Unit): WebSocketHandle = error("missing negotiation")

    override fun connectInbox(url: String, bearer: String, generation: String, onOpen: (Boolean) -> Unit,
        onText: (String) -> Unit, onClosed: (Int, String) -> Unit): WebSocketHandle {
        generations += generation
        open = onOpen
        text = onText
        close = onClosed
        return object : WebSocketHandle {
            override fun close() = Unit
            override fun send(text: String): Boolean {
                SignalingJson.decode(text)?.let { sent += it }
                return true
            }
        }
    }

    val repository = TestArkIdentityRepository(ArkIdentity("ARK-AAAA-AAAA", "A", "t"))
    fun engine(scope: CoroutineScope) = VoipEngine(repository, this, VoipConfig("https://w"), scope, this)
    fun frame(type: String, id: Int = 1) {
        text("""{"type":"$type","from":"ARK-BBBB-BBBB","deliveryId":"00000000-0000-4000-8000-00000000000$id","payload":{"callId":"00000000-0000-4000-8000-000000000010","sdp":"v=0","candidate":"ice"}}""")
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class InboxDeliveryTest {
    private val wire = DeliverySocket()

    @Test fun noReadyWhileClosingAndNoDoubleRetry() = runTest {
        val engine = wire.engine(backgroundScope)
        val a = async { engine.connect() }
        val b = async { engine.connect() }
        runCurrent()
        wire.open(false)
        val close = wire.close
        close(1001, "going away")
        close(1001, "terminal")
        runCurrent()
        assertFalse(a.isCompleted || b.isCompleted)
        advanceTimeBy(950)
        assertEquals(2, wire.generations.size)
        wire.open(false)
        assertTrue(a.await() && b.await())
        close(1000, "superseded")
        advanceTimeBy(2100)
        assertEquals(2, wire.generations.size)
    }

    @Test fun frozenRetryCannotOvertakeWakeAndStaleConnectionIsRefreshed() = runTest {
        val engine = wire.engine(backgroundScope)
        backgroundScope.launch { engine.connect() }
        runCurrent()
        wire.close(1006, "")
        wire.time += 275000
        backgroundScope.launch { engine.awaitWake() }
        runCurrent()
        assertEquals(2, wire.generations.size)
        wire.open(false)
        advanceTimeBy(3000)
        assertEquals(2, wire.generations.size)
        wire.time += 3000
        backgroundScope.launch { engine.awaitWake() }
        runCurrent()
        assertEquals(3, wire.generations.size)
    }

    @Test fun noNetworkNoRetryAndExactlyOneDialPerUsableChange() = runTest {
        wire.initial = null
        val engine = wire.engine(backgroundScope)
        backgroundScope.launch { engine.connect() }
        backgroundScope.launch { engine.awaitWake() }
        advanceTimeBy(4000)
        assertTrue(wire.generations.isEmpty())
        repeat(3) { wire.network("wifi") }
        runCurrent()
        assertEquals(1, wire.generations.size)
        wire.close(1006, "")
        wire.network(null)
        advanceTimeBy(60000)
        assertEquals(1, wire.generations.size)
        repeat(2) { wire.network("wifi") }
        assertEquals(2, wire.generations.size)
        wire.close(1006, "")
        advanceTimeBy(1001)
        assertEquals(3, wire.generations.size)
        wire.open(true)
        repeat(2) { wire.network("cell") }
        assertEquals(4, wire.generations.size)
    }

    @Test fun callEndDuringReplacementDrainIsImmediateAndPreventsLateRing() = runTest {
        val engine = wire.engine(backgroundScope)
        val calls = mutableListOf<IncomingArkCall>()
        backgroundScope.launch { engine.incomingCalls.toList(calls) }
        backgroundScope.launch { engine.connect() }
        runCurrent()
        wire.open(true)
        wire.frame("call-offer")
        wire.network("cell")
        wire.open(true)
        wire.frame("call-end", 2)
        runCurrent()
        assertEquals("call-end", engine.signals.replayCache.last().message.type)
        advanceTimeBy(550)
        wire.frame("call-offer", 3)
        runCurrent()
        assertTrue(calls.isEmpty())
        assertEquals(3, wire.sent.count { it.type == "delivery-ack" })
    }

    @Test fun bufferedOfferSurvivesChangeAndWaitsForALateCollector() = runTest {
        val engine = wire.engine(backgroundScope)
        backgroundScope.launch { engine.connect() }
        runCurrent()
        wire.open(true)
        wire.frame("call-offer")
        runCurrent()
        wire.network("cell")
        wire.open(true)
        wire.frame("ice-candidate", 2)
        advanceTimeBy(600)
        assertEquals(listOf("ice"), engine.incomingCalls.first().iceCandidates)
    }

    @Test fun oldServerGetsNoControlsAndAcknowledgedSendSurvivesSessionAndSocket() = runTest {
        val engine = wire.engine(backgroundScope)
        backgroundScope.launch { engine.connect() }
        runCurrent()
        wire.open(false)
        wire.frame("call-end")
        runCurrent()
        val end = SignalingMessage("call-end", to = "ARK-BBBB-BBBB")
        engine.send(end)
        assertEquals(listOf(end), wire.sent)
        wire.network("cell")
        wire.open(true)
        assertEquals("delivery-ready", wire.sent.last().type)
        engine.send(end)
        val id = checkNotNull(wire.sent.last().deliveryId)
        wire.network("wifi")
        wire.open(true)
        assertEquals(id, wire.sent.last().deliveryId)
        wire.text("""{"type":"delivery-accepted","deliveryId":"$id"}""")
        advanceTimeBy(3000)
        assertEquals(2, wire.sent.count { it.deliveryId == id })
        wire.network("cell")
        wire.open(false)
        assertEquals(2, wire.sent.count { it.deliveryId == id })
    }

    @Test fun duplicateInsideDrainWaitsForProcessingAndStampedEarlyIceSurvives() = runTest {
        val engine = wire.engine(backgroundScope)
        backgroundScope.launch { engine.connect() }
        runCurrent()
        wire.open(true)
        wire.frame("ice-candidate", 2)
        wire.frame("ice-candidate", 2)
        wire.frame("call-offer")
        runCurrent()
        assertTrue(wire.sent.none { it.type == "delivery-ack" })
        advanceTimeBy(501)
        val call = engine.incomingCalls.first()
        assertEquals(listOf("ice"), call.iceCandidates)
        assertEquals(2, wire.sent.count { it.type == "delivery-ack" })
        call.handled()
        assertEquals(3, wire.sent.count { it.type == "delivery-ack" })
    }

    @Test fun outstandingSenderFramesHaveStableIdsBoundedRetriesAndExpiry() = runTest {
        val engine = wire.engine(backgroundScope)
        backgroundScope.launch { engine.connect() }
        runCurrent()
        wire.open(true)
        engine.send(SignalingMessage("call-answer", to = "ARK-BBBB-BBBB"))
        val id = checkNotNull(wire.sent.last().deliveryId)
        advanceTimeBy(2001)
        assertEquals(3, wire.sent.count { it.deliveryId == id })
        wire.time += 31000
        wire.network("mobile")
        wire.open(true)
        assertEquals(3, wire.sent.count { it.deliveryId == id })
    }

    @Test fun concurrentRequestsShareTheSuspendedIdentityReadAndLongColdDial() = runTest {
        val identity = CompletableDeferred<ArkIdentity>()
        var reads = 0
        val repository = object : org.jarsi.arkphone.data.ArkIdentityRepository by wire.repository {
            override val identity = flow { reads++; emit(identity.await()) }
        }
        val engine = VoipEngine(repository, wire, VoipConfig("https://w"), backgroundScope, wire)
        val startup = async { engine.connect() }
        runCurrent()
        val push = async { engine.connect(wake = true) }
        runCurrent()
        assertTrue(wire.generations.isEmpty())
        identity.complete(wire.repository.state.value!!)
        runCurrent()
        wire.time += 2700
        val later = async { engine.connect(wake = true) }
        runCurrent()
        wire.open(true)
        assertTrue(startup.await() && push.await() && later.await())
        assertEquals(1, wire.generations.size)
        assertEquals(1, reads)
    }

    @Test fun aSlowDialStillHoldsTheWakeThroughALateRingAndItsMargin() = runTest {
        val engine = wire.engine(backgroundScope)
        val wake = async { engine.awaitWake() }
        advanceTimeBy(4000)
        wire.time = 4000
        wire.open(false)
        advanceTimeBy(4000)
        assertFalse(wake.isCompleted)
        wire.frame("call-offer")
        engine.incomingCalls.first().ringing()
        advanceTimeBy(500)
        assertFalse(wake.isCompleted)
        runCurrent()
        assertTrue(wake.isCompleted)
        assertTrue(wake.await())
    }

    @Test fun noOfferGetsSixSecondsAfterReadyAndTheMargin() = runTest {
        val engine = wire.engine(backgroundScope)
        val wake = async { engine.awaitWake() }
        advanceTimeBy(2000)
        wire.time = 2000
        wire.open(false)
        advanceTimeBy(6500)
        assertFalse(wake.isCompleted)
        runCurrent()
        assertTrue(wake.isCompleted)
        assertTrue(wake.await())
    }

    @Test fun pushCeilingIncludesTimeBeforeDialAndCutsOffTheRingMargin() = runTest {
        val engine = wire.engine(backgroundScope)
        advanceTimeBy(250)
        wire.time = 250
        val wake = async { engine.awaitWake(began = 0) }
        advanceTimeBy(3750)
        wire.time = 4000
        wire.open(false)
        advanceTimeBy(5300)
        wire.frame("call-offer")
        engine.incomingCalls.first().ringing()
        advanceTimeBy(200)
        assertFalse(wake.isCompleted)
        runCurrent()
        assertTrue(wake.isCompleted)
        assertFalse(wake.await())
    }
}
