package org.jarsi.arkphone.voip.telecom

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import org.jarsi.arkphone.voip.DeliverySocket
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.voip.ArkLink
import org.jarsi.arkphone.voip.IncomingArkCall
import org.jarsi.arkphone.voip.ReachResult
import org.jarsi.arkphone.voip.VoipCallState
import org.jarsi.arkphone.voip.VoipMediaSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class VoipCallCoordinatorTest {

    @Test fun repeatedOfferIsAcknowledgedTwiceButRingsAndLogsOnce() = runTest {
        val wire = DeliverySocket()
        val engine = wire.engine(backgroundScope)
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        backgroundScope.launch { engine.incomingCalls.collect(coordinator::onIncoming) }
        val wake = async { engine.awaitWake() }
        runCurrent()
        wire.open(true)
        wire.frame("call-offer")
        advanceTimeBy(550)
        assertFalse(wake.isCompleted)
        assertEquals(1, wire.sent.count { it.type == "delivery-ack" })
        advanceTimeBy(500)
        assertTrue(wake.isCompleted)
        session.moveTo(VoipCallState.Ended("no-answer"))
        runCurrent()
        wire.frame("call-offer")
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertTrue(wake.isCompleted)
        assertEquals(2, wire.sent.count { it.type == "delivery-ack" })
        assertEquals(1, telecom.added.size)
        assertEquals(1, session.calls.count { it == "notifyRinging" })
        assertEquals(1, callLog.records.size)
    }

    private class FakeSession : VoipMediaSession {
        val calls = mutableListOf<String>()
        var micOn = true
        private val _state = MutableStateFlow<VoipCallState>(VoipCallState.Idle)
        override val state: StateFlow<VoipCallState> = _state
        override val peerRinging = MutableStateFlow(false)
        override fun prepare() { calls += "prepare" }
        override fun placeCall() { calls += "placeCall" }
        override fun answer() { calls += "answer" }
        override fun reject() { calls += "reject" }
        // Like the real session: a hang-up ends the state synchronously,
        // which on Main.immediate reaches the coordinator's observer inline.
        override fun hangUp() {
            calls += "hangUp"
            if (_state.value !is VoipCallState.Ended) {
                _state.value = VoipCallState.Ended("local-hangup")
            }
        }
        override fun microphoneFailed() {
            calls += "failed"
            moveTo(VoipCallState.Ended("microphone-failed"))
        }
        override fun setMicEnabled(enabled: Boolean) { micOn = enabled }
        override fun notifyRinging() { calls += "notifyRinging" }
        fun moveTo(next: VoipCallState) { _state.value = next }
    }

    private class FakeTelecom(var accepts: Boolean = true) : VoipTelecom {
        var registeredName: String? = null
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val answered = mutableListOf<String>()
        var lastAnswer: (suspend () -> Boolean)? = null
        var lastDisconnect: (() -> Unit)? = null
        var lastFailed: (() -> Unit)? = null
        lateinit var report: (org.jarsi.arkphone.telecom.SpeakerRoutes) -> Unit
        val automatic = mutableListOf<String>()
        override fun requestAutomaticSpeaker(id: String) { automatic += id }
        /** Refuses inside add() itself, as Main.immediate lets addCall do. */
        var failInline = false
        var holdRegistration = false
        var registration: (() -> Unit)? = null
        override fun add(
            handle: VoipCallHandle,
            onReady: () -> Unit,
            onSystemAnswer: suspend () -> Boolean,
            onSystemDisconnect: () -> Unit,
            onRoutes: (org.jarsi.arkphone.telecom.SpeakerRoutes) -> Unit,
            onFailed: () -> Unit,
        ): Boolean {
            if (!accepts) return false
            report = onRoutes
            registeredName = handle.displayName
            added += handle.id
            lastAnswer = onSystemAnswer
            lastDisconnect = onSystemDisconnect
            lastFailed = onFailed
            when {
                failInline -> onFailed()
                holdRegistration -> registration = onReady
                else -> onReady()
            }
            return true
        }
        override fun answered(id: String) { answered += id }
        override fun setActive(id: String) = Unit
        override fun requestSpeaker(id: String, speakerOn: Boolean) {
            speakerRequests += id to speakerOn
        }
        override fun remove(id: String, onReleased: () -> Unit) {
            removed += id
            if (holdRelease) pendingRelease = onReleased else onReleased()
        }
        fun releaseNow() {
            pendingRelease?.invoke()
            pendingRelease = null
        }
        val speakerRequests = mutableListOf<Pair<String, Boolean>>()
        var holdRelease = false
        var pendingRelease: (() -> Unit)? = null
    }

    private class FakeUi : VoipCallUi {
        val events = mutableListOf<String>()
        var lastHandle: VoipCallHandle? = null
        override fun added(handle: VoipCallHandle) {
            events += "added"
            lastHandle = handle
        }
        override fun changed() { events += "changed" }
        override fun removed(id: String) { events += "removed" }
        override fun showOngoing(handle: VoipCallHandle) { events += "showOngoing" }
        override fun silenceRinging(handle: VoipCallHandle) { events += "silenceRinging" }
        override fun clearNotification() { events += "clearNotification" }
        override fun openCallScreen() { events += "openCallScreen" }
        var denyService = false
        var deferMicrophone = false
        var pending: ((Boolean) -> Unit)? = null
        override fun startCallService(handle: VoipCallHandle, microphone: Boolean, result: (Boolean) -> Unit) {
            if (denyService) throw SecurityException("microphone")
            events += if (microphone) "startCallService" else "showIncoming"
            if (microphone && deferMicrophone) pending = result else result(true)
        }
        override fun stopCallService() { events += "stopCallService" }
        var audioController: org.jarsi.arkphone.telecom.InCallAudioController? = null
        override fun attachAudioControls(
            controller: org.jarsi.arkphone.telecom.InCallAudioController,
        ) {
            audioController = controller
        }
        override fun detachAudioControls() { audioController = null }
        override fun routesChanged(id: String, routes: org.jarsi.arkphone.telecom.SpeakerRoutes) = Unit
        override fun audioStateChanged(muted: Boolean, speakerOn: Boolean, earpiece: Boolean) {
            events += "audio muted=$muted speaker=$speakerOn"
        }
    }

    private class FakeCallLog : ArkCallLog {
        val records = mutableListOf<ArkCallRecord>()
        override fun record(record: ArkCallRecord) { records += record }
        override fun unreadMissedCount(): Int = records.count { it.type == ArkCallType.MISSED }
    }

    private class FakeReach(private val reachable: Boolean, private val delayMs: Long = 0L) :
        suspend (String, Long) -> ReachResult {
        override suspend fun invoke(code: String, timeoutMs: Long): ReachResult {
            // A real reach answers from the socket thread, so the caller
            // resumes as a dispatched task, not inside the launch that
            // started it.
            if (delayMs > 0L) delay(delayMs)
            return if (reachable) ReachResult.ONLINE else ReachResult.OFFLINE
        }
    }

    private class FakeRingback : RingbackController {
        var playing = false
        var startCount = 0
        override fun start() {
            playing = true
            startCount++
        }
        override fun stop() { playing = false }
    }

    private val session = FakeSession()
    private val telecom = FakeTelecom()
    private val ui = FakeUi()
    private val callLog = FakeCallLog()
    private val ringback = FakeRingback()
    private val missed = mutableListOf<ArkCallRecord>()
    private val createdCallIds = mutableListOf<String?>()

    /** Numbers of carrier calls as they start ringing on this phone. */
    private val carrierRinging = MutableSharedFlow<String?>(extraBufferCapacity = 8)

    private val link = ArkLink(
        numberKey = "445552841",
        number = "+358 44 5552841",
        code = "ARK-BBBB-BBBB",
        nickname = "Jarsi",
        publicKey = "pk",
        linkedAtMillis = 1_000L,
    )

    private fun coordinator(
        scope: CoroutineScope,
        reach: suspend (String, Long) -> ReachResult,
        links: List<ArkLink> = listOf(link),
        cachedName: (List<String>) -> String? = { null },
        contactName: suspend (List<String>) -> String? = { null },
        blockCheck: suspend (String?) -> Boolean = { false },
        hasMic: () -> Boolean = { true },
        arkEnabled: suspend () -> Boolean = { true },
        refreshLinks: suspend () -> Unit = {},
        carrierFeed: Flow<String?> = carrierRinging,
    ) = VoipCallCoordinator(
        reachCheck = reach,
        sessionFactory = { _, _, _, _, callId, _, _ ->
            createdCallIds += callId
            session
        },
        telecom = telecom,
        ui = ui,
        linksForCode = { links },
        cachedName = cachedName,
        contactName = contactName,
        callLog = callLog,
        missedCalls = { missed += it },
        clock = Clock { 1_000L },
        scope = scope,
        blockCheck = blockCheck,
        hasMicPermission = hasMic,
        arkCallsEnabled = arkEnabled,
        ringback = ringback,
        refreshLinkCache = refreshLinks,
        carrierCallRinging = carrierFeed,
    )

    private fun names(incoming: Boolean, owners: Int) = runTest {
        val people = (1..owners).map {
            org.jarsi.arkphone.looks.LookContact(it.toLong(), "k$it", listOf(it.toLong()), listOf("0445552841"), "Helper")
        }
        val book = org.jarsi.arkphone.looks.LookBook(people, "FI")
        val expected = if (owners == 1) "Helper" else link.nickname
        val coordinator = coordinator(backgroundScope, FakeReach(true),
            cachedName = { book.byNumbers(it)?.name }, contactName = { book.byNumbers(it)?.name })
        if (incoming) coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        else assertTrue(coordinator.startCall(link) {})
        runCurrent()
        assertEquals(expected, telecom.registeredName)
        assertEquals(expected, ui.lastHandle!!.displayName)
        session.moveTo(VoipCallState.Ended(if (incoming) "local-reject" else "local-hangup"))
        runCurrent()
        assertEquals(expected, callLog.records.single().displayName)
    }

    @Test fun incomingNamedContact() = names(true, 1)
    @Test fun outgoingNamedContact() = names(false, 1)
    @Test fun incomingNoContact() = names(true, 0)
    @Test fun outgoingNoContact() = names(false, 0)
    @Test fun incomingSharedNumber() = names(true, 2)
    @Test fun outgoingSharedNumber() = names(false, 2)

    @Test fun aColdOutgoingLookupUpdatesTheOngoingCallAndThePlatformLogRow() = runTest {
        val name = CompletableDeferred<String>()
        val coordinator = coordinator(backgroundScope, FakeReach(true), contactName = { name.await() })
        coordinator.startCall(link) {}
        runCurrent()
        session.moveTo(VoipCallState.InCall)
        runCurrent()
        name.complete("Helper")
        runCurrent()
        assertEquals("Helper", ui.lastHandle!!.displayName)
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        SystemArkCallLog(context).record(callLog.records.single())
        val row = org.robolectric.Shadows.shadowOf(context.contentResolver).insertStatements.last()
        assertEquals(android.provider.CallLog.Calls.CONTENT_URI, row.uri)
        assertEquals("Helper", row.contentValues.getAsString(android.provider.CallLog.Calls.CACHED_NAME))
    }

    @Test fun aSlowNameDoesNotDelayRingAndAnEarlyRejectStillWritesTheResolvedName() = runTest {
        val result = CompletableDeferred<String>()
        val coordinator = coordinator(backgroundScope, FakeReach(true), contactName = { result.await() })
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        assertTrue("showIncoming" in ui.events)
        assertEquals(link.nickname, ui.lastHandle!!.displayName)
        session.moveTo(VoipCallState.Ended("local-reject"))
        runCurrent()
        assertTrue("removed" in ui.events)
        val before = ui.events.toList()
        result.complete("Helper")
        runCurrent()
        assertEquals(before, ui.events)
        assertEquals("Helper", callLog.records.single().displayName)
    }

    @Test fun lateNameRefreshesLiveCallWithoutAnotherServiceStart() = runTest {
        val result = CompletableDeferred<String>()
        val coordinator = coordinator(backgroundScope, FakeReach(true), contactName = { result.await() })
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        val changes = ui.events.count { it == "changed" }
        result.complete("Helper")
        runCurrent()
        assertEquals("Helper", ui.lastHandle!!.displayName)
        assertEquals(changes + 1, ui.events.count { it == "changed" })
        assertEquals(1, ui.events.count { it == "showIncoming" })
    }

    private val otherLink = link.copy(numberKey = "2", number = "0401112222", nickname = "Someone else")

    @Test fun blockingHiddenNumbersDoesNotBlockALinkedCodeOrLoseTheMissedCaller() = runTest {
        val checked = mutableListOf<String?>()
        val coordinator = coordinator(backgroundScope, FakeReach(true),
            links = listOf(link, otherLink), blockCheck = { checked.add(it); it == null })
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        assertEquals(listOf(link.number), checked)
        assertTrue("showIncoming" in ui.events)
        assertEquals(link.number, ui.lastHandle!!.number)
        assertEquals(link.nickname, ui.lastHandle!!.displayName)
        assertFalse(ui.lastHandle!!.canIdentify)
        session.moveTo(VoipCallState.Ended("no-answer"))
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        assertEquals(link.number, callLog.records.single().number)
        assertEquals(link.number, missed.single().number)
    }

    private fun duplicateCode(incoming: Boolean, same: Boolean) = runTest {
        val first = org.jarsi.arkphone.looks.LookContact(1, "a", listOf(1), listOf("0445552841"), "Helper")
        val second = first.copy(id = 2, key = "b", rawIds = listOf(2L), numbers = listOf(otherLink.number))
        val people = if (same) listOf(first.copy(numbers = first.numbers + second.numbers)) else listOf(first, second)
        val book = org.jarsi.arkphone.looks.LookBook(people, "FI")
        val coordinator = coordinator(backgroundScope, FakeReach(true),
            links = listOf(link, otherLink), contactName = { book.byNumbers(it)?.name })
        if (incoming) coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        else assertTrue(coordinator.startCall(otherLink) {})
        runCurrent()
        val handle = ui.lastHandle!!
        val chosen = if (incoming) link else otherLink
        assertEquals(chosen.number, handle.number)
        assertEquals(listOf(link.number, otherLink.number), handle.linkedNumbers)
        assertEquals(if (same) "Helper" else chosen.nickname, handle.displayName)
        assertEquals(same, handle.canIdentify)
    }

    @Test fun incomingBothLinksBelongToOneContact() = duplicateCode(true, true)
    @Test fun outgoingBothLinksBelongToOneContact() = duplicateCode(false, true)
    @Test fun incomingLinksBelongToDifferentContacts() = duplicateCode(true, false)
    @Test fun outgoingLinksBelongToDifferentContacts() = duplicateCode(false, false)

    @Test fun matchingNicknameStillEnablesTheLookAfterALateCommonContactMatch() = runTest {
        val result = CompletableDeferred<String>()
        val coordinator = coordinator(backgroundScope, FakeReach(true),
            links = listOf(link, otherLink), contactName = { result.await() })
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        assertTrue("showIncoming" in ui.events)
        assertFalse(ui.lastHandle!!.canIdentify)
        val changes = ui.events.count { it == "changed" }
        result.complete(link.nickname)
        runCurrent()
        assertTrue(ui.lastHandle!!.canIdentify)
        assertEquals(changes + 1, ui.events.count { it == "changed" })
        assertEquals(1, ui.events.count { it == "showIncoming" })
    }

    @Test
    fun anOutgoingCallPlaysRingbackWhileThePeerRings() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { }
        runCurrent()
        assertFalse(ringback.playing)
        session.peerRinging.value = true
        runCurrent()
        assertTrue(ringback.playing)
        session.peerRinging.value = false
        runCurrent()
        assertFalse(ringback.playing)
        assertEquals(1, ringback.startCount)
    }

    @Test
    fun finishingTheCallStopsRingbackEvenIfThePeerFlagStaysUp() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { }
        runCurrent()
        session.peerRinging.value = true
        runCurrent()
        assertTrue(ringback.playing)
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        assertFalse(ringback.playing)
    }

    @Test
    fun anIncomingCallNeverPlaysRingback() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        session.peerRinging.value = true
        runCurrent()
        assertFalse(ringback.playing)
    }

    @Test
    fun theRingingPhoneTellsTheCallerOnceItsSurfacesAreUp() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        assertTrue(session.calls.contains("notifyRinging"))
        assertTrue(ui.events.contains("showIncoming"))
    }

    @Test
    fun anIncomingCallIsDroppedWhileARestoreHoldsAdmission() = runTest {
        // A backup restore swaps the identity under the signaling client; a
        // call admitted meanwhile would lose its answer and hang-up frames.
        // The caller's connect timeout hands the same call to the carrier.
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        assertTrue(coordinator.holdForRestore())
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        assertFalse(ui.events.contains("showIncoming"))
        assertTrue(session.calls.isEmpty())

        coordinator.releaseRestoreHold()
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        assertTrue(ui.events.contains("showIncoming"))
    }

    @Test
    fun anOutgoingCallGoesToTheCarrierWhileARestoreHoldsAdmission() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        assertTrue(coordinator.holdForRestore())
        assertFalse(coordinator.startCall(link) { })
        assertTrue(session.calls.isEmpty())
    }

    @Test
    fun aSecondRestoreCannotTakeTheHoldWhileOneIsHeld() = runTest {
        // A slow restore outlives its screen (NonCancellable); a second one
        // from a fresh Settings screen must not share the hold, or the
        // first one's release would admit calls under the second's swap.
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        assertTrue(coordinator.holdForRestore())
        assertFalse(coordinator.holdForRestore())
        coordinator.releaseRestoreHold()
        assertTrue(coordinator.holdForRestore())
    }

    @Test
    fun releasingTheHoldRefreshesTheLinkCacheBeforeCallsAreAdmitted() = runTest {
        // The restore replaced the link table; the cache's collector may
        // not have caught up, and the next call is admitted against it.
        val events = mutableListOf<String>()
        lateinit var coordinator: VoipCallCoordinator
        coordinator = coordinator(
            backgroundScope, FakeReach(reachable = true),
            refreshLinks = {
                events += "refresh"
                // Still held while the cache is being refreshed.
                events += if (coordinator.holdForRestore()) "open" else "held"
            },
        )
        assertTrue(coordinator.holdForRestore())
        coordinator.releaseRestoreHold()
        assertEquals(listOf("refresh", "held"), events)
        assertTrue(coordinator.holdForRestore())
    }

    @Test
    fun anIncomingCallThatWaitedAcrossARestoreIsDropped() = runTest {
        // onIncoming suspends on the link cache and the rules; a restore
        // that starts AND ends meanwhile leaves the hold released, but the
        // call belongs to the identity the client no longer runs under.
        val rules = CompletableDeferred<Boolean>()
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true), blockCheck = { rules.await() })
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        assertTrue(coordinator.holdForRestore())
        coordinator.releaseRestoreHold()
        rules.complete(false)
        runCurrent()
        assertFalse(ui.events.contains("showIncoming"))
        assertTrue(session.calls.isEmpty())
    }

    @Test
    fun aLiveArkCallRefusesTheRestoreHold() = runTest {
        // Ringing counts: the call is not in CallController yet, but it is
        // already bound to the client the restore would drop.
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        assertFalse(coordinator.holdForRestore())
        // A refused hold holds nothing: the next call still rings.
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        telecom.releaseNow()
        // The fake is reused. A real second call gets a fresh, live session.
        session.moveTo(VoipCallState.Ringing("sdp"))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        assertEquals(2, ui.events.count { it == "showIncoming" })
    }

    @Test
    fun anInlineTelecomRefusalNeverNotifiesTheCaller() = runTest {
        telecom.failInline = true
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        assertFalse(session.calls.contains("notifyRinging"))
    }

    @Test
    fun aRefusingPlatformMeansTheCallerMustUseTheCarrier() = runTest {
        telecom.accepts = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        assertFalse(coordinator.startCall(link) { })
        assertTrue(session.calls.isEmpty())
    }

    @Test
    fun theMasterSwitchIsReadFromLoadedSettingsNotTheDefault() = runTest {
        // Cold FCM start: the link cache can be ready before DataStore's
        // first emission. The switch must wait for the real value — the
        // default is true, and a disabled phone would ring anyway.
        val coordinator = coordinator(
            backgroundScope,
            FakeReach(reachable = true),
            arkEnabled = {
                kotlinx.coroutines.delay(1_000)
                false
            },
        )
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        advanceTimeBy(1_100)
        runCurrent()
        assertFalse(ui.events.contains("added"))
    }

    @Test
    fun anIncomingSessionIsScopedToTheOffersCallId() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(
            IncomingArkCall("ARK-BBBB-BBBB", "sdp", callId = "call-x"),
        )
        runCurrent()
        assertEquals(listOf<String?>("call-x"), createdCallIds)
    }

    @Test
    fun anInlineTelecomRefusalOnAnIncomingCallNeverBlipsTheRing() = runTest {
        telecom.failInline = true
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        // The platform refused before ring() resumed: the phone must not
        // flash a ring, announcement, or call screen for the dead call.
        assertFalse(ui.events.contains("showIncoming"))
        assertFalse(ui.events.contains("openCallScreen"))
        assertTrue(session.calls.contains("hangUp"))
        // The state observer must still run, so the Ended state finishes
        // the call and frees the one-call slot.
        session.moveTo(VoipCallState.Ended("local-hangup"))
        runCurrent()
        assertEquals(listOf(telecom.added.single()), telecom.removed)
    }

    @Test
    fun anInlineTelecomRefusalLeavesNoZombieCall() = runTest {
        var fellBack = 0
        telecom.failInline = true
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        assertTrue(coordinator.startCall(link) { fellBack++ })
        runCurrent()
        assertEquals(1, fellBack)
        // The handle was finished before add() returned: adding it to the UI
        // afterwards would leave a call nothing can ever remove.
        assertFalse(ui.events.contains("added"))
        assertFalse(ui.events.contains("openCallScreen"))
    }

    @Test fun refusedWakeFallsBackAtTheReplyAndNeverPlacesAnOffer() = runTest {
        val wire = DeliverySocket()
        val engine = wire.engine(backgroundScope)
        val coordinator = coordinator(backgroundScope, engine::reach)
        val fallbacks = mutableListOf<Long>()
        assertTrue(coordinator.startCall(link) { fallbacks += testScheduler.currentTime })
        runCurrent()
        wire.open(true)
        runCurrent()
        assertEquals(link.code, wire.sent.single { it.type == "reach-query" }.to)
        advanceTimeBy(37)
        assertTrue(fallbacks.isEmpty())
        wire.text("""{"type":"reach-reply","from":"${link.code}","payload":{"online":false,"limited":true}}""")
        runCurrent()
        assertEquals(listOf(37L), fallbacks)
        wire.text("""{"type":"reach-reply","from":"${link.code}","payload":{"online":true}}""")
        advanceTimeBy(VOIP_REACH_TIMEOUT_MS + 1)
        assertEquals(listOf(37L), fallbacks)
        assertFalse(session.calls.contains("placeCall"))
        assertEquals(listOf(telecom.added.single()), telecom.removed)
    }

    @Test
    fun anUnreachablePeerFallsBackToTheCarrierWithoutRinging() = runTest {
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = false))
        assertTrue(coordinator.startCall(link) { fellBack = true })
        runCurrent()
        assertTrue(fellBack)
        assertFalse(session.calls.contains("placeCall"))
        assertEquals(listOf(telecom.added.single()), telecom.removed)
    }

    @Test
    fun aReachablePeerGetsAnOfferAndTheCallScreenOpens() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        assertTrue(coordinator.startCall(link) { })
        runCurrent()
        assertEquals(listOf("prepare", "placeCall"), session.calls)
        assertTrue(ui.events.contains("added"))
        assertTrue(ui.events.contains("openCallScreen"))
    }

    @Test
    fun aCallThatNeverConnectsFallsBackAtFifteenSeconds() = runTest {
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        assertFalse(fellBack)
        advanceTimeBy(VOIP_CONNECT_TIMEOUT_MS + 100)
        runCurrent()
        assertTrue(fellBack)
        assertTrue(session.calls.contains("hangUp"))
        assertTrue(ui.events.contains("removed"))
    }

    @Test
    fun aRingingCallIsNotTornDownAtFifteenSeconds() = runTest {
        // The callee's phone is audibly ringing; a normal answer takes
        // 20-30 s. Cutting over to the carrier mid-ring turns one call into
        // a confusing double ring on both ends.
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        session.peerRinging.value = true
        runCurrent()
        advanceTimeBy(VOIP_CONNECT_TIMEOUT_MS + 100)
        runCurrent()
        assertFalse(fellBack)
    }

    @Test
    fun aRingingCallStillFallsBackOnceTheRingWindowCloses() = runTest {
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        session.peerRinging.value = true
        runCurrent()
        advanceTimeBy(VOIP_RING_TIMEOUT_MS + 100)
        runCurrent()
        assertTrue(fellBack)
        assertTrue(session.calls.contains("hangUp"))
    }

    @Test
    fun anUnansweredIncomingRingOutlivesTheCallersRingWindow() = runTest {
        // The callee's own guard must fire only after the caller's ring
        // window has closed — otherwise the callee hangs up first and the
        // caller never falls back to the carrier.
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "sdp"))
        runCurrent()
        advanceTimeBy(VOIP_RING_TIMEOUT_MS + 100)
        runCurrent()
        assertFalse(session.calls.contains("hangUp"))
        advanceTimeBy(VOIP_INCOMING_RING_TIMEOUT_MS - VOIP_RING_TIMEOUT_MS)
        runCurrent()
        assertTrue(session.calls.contains("hangUp"))
    }

    @Test
    fun aConnectedCallIsNotTornDownByTheTimeout() = runTest {
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        session.moveTo(VoipCallState.InCall)
        advanceTimeBy(VOIP_CONNECT_TIMEOUT_MS + 100)
        runCurrent()
        assertFalse(fellBack)
        assertTrue(ui.events.contains("startCallService"))
    }

    @Test
    fun aDeclinedCallDoesNotFallBackToTheCarrier() = runTest {
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        session.moveTo(VoipCallState.Ended("rejected"))
        runCurrent()
        assertFalse(fellBack)
        assertTrue(ui.events.contains("removed"))
    }

    @Test
    fun anIncomingCallRingsThroughTheExistingNotification() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        assertTrue(ui.events.contains("showIncoming"))
        assertTrue(ui.events.contains("added"))
        assertTrue(ui.events.contains("openCallScreen"))
        assertEquals(listOf(ui.lastHandle!!.id), telecom.added)
    }

    @Test
    fun aSecondCallWhileOneIsUpIsRefused() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { }
        runCurrent()
        assertFalse(coordinator.startCall(link) { })
    }

    @Test
    fun anAnsweredCallIsWrittenToTheCallLog() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { }
        runCurrent()
        session.moveTo(VoipCallState.InCall)
        runCurrent()
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        assertEquals(ArkCallType.OUTGOING, callLog.records.single().type)
        assertTrue(missed.isEmpty())
    }

    @Test
    fun anUnansweredIncomingCallLeavesAMissedCall() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        session.moveTo(VoipCallState.Ended("no-answer"))
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertEquals(ArkCallType.MISSED, callLog.records.single().type)
        assertEquals(1, missed.size)
    }

    @Test
    fun aCarrierFallbackIsNotLoggedAsAnArkCall() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = false))
        coordinator.startCall(link) { }
        runCurrent()
        assertTrue(callLog.records.isEmpty())
    }

    @Test
    fun theSystemAnswerAndDisconnectReachTheSession() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        telecom.lastAnswer!!()
        telecom.lastDisconnect!!()
        assertEquals(listOf("notifyRinging", "answer", "hangUp"), session.calls)
    }

    @Test
    fun anUnlinkedCallerNeverRings() = runTest {
        val coordinator = coordinator(
            backgroundScope,
            FakeReach(reachable = true),
            links = emptyList(),
        )
        coordinator.onIncoming(IncomingArkCall("ARK-EEEE-EEEE", "v=0"))
        runCurrent()
        assertTrue(telecom.added.isEmpty())
        assertTrue(ui.events.isEmpty())
    }

    @Test
    fun aBlockedNumberNeverRings() = runTest {
        val coordinator = coordinator(
            backgroundScope,
            FakeReach(reachable = true),
            blockCheck = { true },
        )
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        assertTrue(telecom.added.isEmpty())
        assertTrue(ui.events.isEmpty())
    }

    @Test
    fun withoutMicPermissionTheCarrierPlacesTheCall() = runTest {
        var granted = true
        val coordinator =
            coordinator(backgroundScope, FakeReach(reachable = true), hasMic = { granted })
        assertTrue(coordinator.canStartCall())
        granted = false
        assertFalse(coordinator.canStartCall())
        assertFalse(coordinator.startCall(link) { })
        assertTrue(session.calls.isEmpty())
        assertTrue(telecom.added.isEmpty())
    }

    @Test
    fun anEarlySessionFailureFallsBackToTheCarrier() = runTest {
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        session.moveTo(VoipCallState.Ended("no-turn"))
        runCurrent()
        assertTrue(fellBack)
        assertTrue(ui.events.contains("removed"))
        // One call from the user's point of view: the carrier row is the row.
        assertTrue(callLog.records.isEmpty())
    }

    @Test
    fun aTelecomWithdrawalEndsTheSessionBeforeTheCarrierDials() = runTest {
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        telecom.lastFailed!!()
        runCurrent()
        assertTrue(fellBack)
        // The peer must stop ringing and the adapter must close — cancelling
        // the scope alone does neither.
        assertTrue(session.calls.contains("hangUp"))
    }

    @Test
    fun theCarrierDialsOnlyAfterTelecomReleasedTheArkCall() = runTest {
        // Field-hit 2026-08-09 16:56: the fallback raced the asynchronous
        // Telecom disconnect and was rejected as a second concurrent call.
        telecom.holdRelease = true
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = false))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        assertFalse(fellBack)
        telecom.releaseNow()
        assertTrue(fellBack)
    }

    @Test
    fun aFallbackWhoseHangUpEndsTheSessionInlineWritesNoArkRow() =
        runTest(UnconfinedTestDispatcher()) {
            // Field-hit 2026-09-21 16:12 (and every fallback since 08-05): the
            // production dispatcher is Main.immediate, so the Ended state the
            // hang-up produces reached the observer inside fallBack, which
            // logged a deliberate "local-hangup" ARK row and then dialed the
            // carrier without waiting for Telecom to release the ARK call.
            telecom.holdRelease = true
            var fellBack = false
            val coordinator =
                coordinator(backgroundScope, FakeReach(reachable = false, delayMs = 10L))
            coordinator.startCall(link) { fellBack = true }
            advanceTimeBy(11L)
            runCurrent()
            assertTrue(session.calls.contains("hangUp"))
            assertTrue(callLog.records.isEmpty())
            assertFalse(fellBack)
            telecom.releaseNow()
            assertTrue(fellBack)
        }

    @Test
    fun aConnectTimeoutFallbackWritesNoArkRowWhenTheHangUpEndsInline() =
        runTest(UnconfinedTestDispatcher()) {
            var fellBack = false
            val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
            coordinator.startCall(link) { fellBack = true }
            runCurrent()
            advanceTimeBy(VOIP_CONNECT_TIMEOUT_MS + 1)
            runCurrent()
            assertTrue(fellBack)
            assertTrue(callLog.records.isEmpty())
        }

    @Test
    fun startCallPreparesTheSessionWhileTheReachCheckRuns() = runTest {
        val coordinator =
            coordinator(backgroundScope, FakeReach(reachable = true, delayMs = 10L))
        coordinator.startCall(link) { }
        runCurrent()
        assertEquals(listOf("prepare"), session.calls)
        advanceTimeBy(11L)
        runCurrent()
        assertEquals(listOf("prepare", "placeCall"), session.calls)
    }

    @Test
    fun anIncomingRingThatTimesOutLeavesAMissedCall() = runTest {
        // The callee's guard on a ring nothing ever ended (caller vanished
        // without a call-end): the phone rang, nobody answered — a missed
        // call, not a silent teardown (external review 2026-09-22, P2).
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        advanceTimeBy(VOIP_INCOMING_RING_TIMEOUT_MS + 1)
        runCurrent()
        assertTrue(session.calls.contains("hangUp"))
        assertTrue(ui.events.contains("removed"))
        // The row waits out the carrier-fallback window like any other
        // unanswered ring; the guard itself does not know why nobody ended it.
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertEquals(ArkCallType.MISSED, callLog.records.single().type)
        assertEquals(1, missed.size)
    }

    @Test
    fun aDisabledMasterSwitchDropsIncomingArkCalls() = runTest {
        val coordinator =
            coordinator(backgroundScope, FakeReach(reachable = true), arkEnabled = { false })
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        assertTrue(telecom.added.isEmpty())
        assertTrue(ui.events.isEmpty())
    }

    @Test
    fun anIncomingCallWithoutMicPermissionNeverRings() = runTest {
        val coordinator =
            coordinator(backgroundScope, FakeReach(reachable = true), hasMic = { false })
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        assertTrue(telecom.added.isEmpty())
        assertTrue(ui.events.isEmpty())
    }

    @Test
    fun aTelecomWithdrawalOnAnOutgoingCallFallsBack() = runTest {
        var fellBack = false
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fellBack = true }
        runCurrent()
        telecom.lastFailed!!()
        runCurrent()
        assertTrue(fellBack)
    }

    @Test
    fun answeringInArkUiAlsoAnswersTheTelecomCall() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        ui.lastHandle!!.answer()
        assertEquals(listOf(ui.lastHandle!!.id), telecom.answered)
        assertEquals(listOf("notifyRinging", "answer"), session.calls)
        // The ringtone dies with the answer, not with the media connecting.
        assertTrue(ui.events.contains("silenceRinging"))
    }

    @Test fun postingCannotBeatTelecomWatchingForTheIncomingCallStyle() = runTest {
        telecom.holdRegistration = true
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        assertFalse("showIncoming" in ui.events)
        telecom.registration!!()
        runCurrent()
        assertEquals(1, ui.events.count { it == "showIncoming" })
    }

    @Test fun earlyOutgoingPromotionRefreshesCallStyleOnceTelecomIsWatching() = runTest {
        telecom.holdRegistration = true
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        coordinator.startCall(link) {}
        runCurrent()
        assertTrue("startCallService" in ui.events)
        assertFalse("showOngoing" in ui.events)
        telecom.registration!!()
        runCurrent()
        assertTrue("showOngoing" in ui.events)
        assertEquals(1, ui.events.count { it == "startCallService" })
    }

    @Test fun aRecorderThatNeverStartsLeavesAMissedCallAfterTheMergeWindow() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        ui.lastHandle!!.answer()
        session.microphoneFailed()
        runCurrent()
        assertTrue(missed.isEmpty())
        advanceTimeBy(20_001)
        runCurrent()
        assertEquals(1, missed.size)
    }

    @Test fun refusedRingCannotAnnounceRingingOrOpenTheCallScreen() = runTest {
        ui.denyService = true
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        assertEquals(listOf("failed"), session.calls)
        assertFalse("openCallScreen" in ui.events)
        assertTrue("removed" in ui.events)
    }

    @Test fun systemAnswerRefusalDoesNotSucceedOrActivate() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        ui.denyService = true
        assertFalse(telecom.lastAnswer!!())
        runCurrent()
        assertEquals(listOf("notifyRinging", "failed"), session.calls)
        assertTrue(telecom.answered.isEmpty())
        assertTrue("removed" in ui.events)
    }

    @Test fun technicalEndHandsOffOnlyBeforeConnectionAndAfterTelecomRelease() = runTest {
        for (connected in listOf(false, true)) {
            var fallback = 0
            session.moveTo(VoipCallState.Idle)
            val coordinator = coordinator(backgroundScope, FakeReach(true))
            telecom.holdRelease = true
            coordinator.startCall(link) { fallback++ }
            runCurrent()
            if (connected) {
                session.moveTo(VoipCallState.InCall)
                runCurrent()
            }
            session.moveTo(VoipCallState.Ended("microphone-failed"))
            runCurrent()
            assertEquals(0, fallback)
            telecom.releaseNow()
            assertEquals(if (connected) 0 else 1, fallback)
        }
    }

    @Test fun deniedPromotionDoesNotAnswerAndLeavesOneMissedCall() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        ui.deferMicrophone = true
        ui.lastHandle!!.answer()
        ui.lastHandle!!.answer()
        assertTrue(telecom.answered.isEmpty())
        assertEquals(listOf("notifyRinging"), session.calls)
        assertEquals(1, ui.events.count { it == "startCallService" })
        ui.pending!!(false)
        runCurrent()
        ui.pending!!(true)
        advanceTimeBy(20_001)
        runCurrent()
        assertEquals(listOf("notifyRinging", "failed"), session.calls)
        assertTrue(telecom.answered.isEmpty())
        assertEquals(1, missed.size)
    }

    @Test fun systemAnswerWaitsForPromotionAndNeverEchoesItToTelecom() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        ui.deferMicrophone = true
        val answer = launch { telecom.lastAnswer!!() }
        runCurrent()
        assertFalse(answer.isCompleted)
        assertFalse("answer" in session.calls)
        ui.pending!!(true)
        runCurrent()
        assertTrue(answer.isCompleted)
        assertEquals(listOf("notifyRinging", "answer"), session.calls)
        assertTrue(telecom.answered.isEmpty())
    }

    @Test fun noServiceCallbackTimesOutAndCannotReviveAnOutgoingCall() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(true))
        ui.deferMicrophone = true
        var fallback = 0
        coordinator.startCall(link) { fallback++ }
        runCurrent()
        assertTrue(session.calls.isEmpty())
        advanceTimeBy(4_000)
        runCurrent()
        ui.pending!!(true)
        assertEquals(1, fallback)
        assertFalse("placeCall" in session.calls)
    }

    @Test fun outgoingServiceRefusalFallsBackBeforeMediaOrReach() = runTest {
        ui.denyService = true
        var fallback = 0
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.startCall(link) { fallback++ }
        runCurrent()
        assertEquals(1, fallback)
        assertFalse("placeCall" in session.calls)
        assertTrue("removed" in ui.events)
    }

    @Test
    fun theForegroundServiceCoversIceNegotiation() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        assertFalse(ui.events.contains("startCallService"))
        ui.lastHandle!!.answer()
        assertTrue(ui.events.contains("startCallService"))
        session.moveTo(VoipCallState.Connecting)
        runCurrent()
        session.moveTo(VoipCallState.InCall)
        runCurrent()
        assertEquals(1, ui.events.count { it == "startCallService" })
    }

    @Test
    fun theMuteAndSpeakerButtonsActOnTheArkCall() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        val audio = ui.audioController!!
        audio.applyMuted(true)
        assertFalse(session.micOn)
        audio.applyRoute(true)
        assertEquals(listOf(ui.lastHandle!!.id to true), telecom.speakerRequests)
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        assertTrue(ui.audioController == null)
    }

    @Test
    fun anAnsweredButNeverConnectedCallIsNotMissed() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        telecom.lastAnswer!!()
        session.moveTo(VoipCallState.Ended("connection-failed"))
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertEquals(ArkCallType.INCOMING, callLog.records.single().type)
        assertTrue(missed.isEmpty())
    }

    // The callee's side of a carrier fallback: the caller's attempt rang (or
    // was even answered) here, died, and the caller dialed the carrier — one
    // call from the user's point of view, so the ARK row must not be written
    // next to the carrier row of the same call (field data 2026-08-09,
    // 2026-08-20: ARK missed row + carrier row seconds apart).

    @Test
    fun anIncomingRingTheCallerAbandonsIsNotLoggedWhenTheCarrierCallFollows() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        assertTrue(callLog.records.isEmpty())
        assertTrue(missed.isEmpty())
        assertTrue(ui.events.contains("removed"))
        carrierRinging.tryEmit("0445552841")
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertTrue(callLog.records.isEmpty())
        assertTrue(missed.isEmpty())
    }

    @Test
    fun anIncomingRingTheCallerAbandonsIsLoggedMissedWhenNoCarrierCallFollows() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS - 1)
        runCurrent()
        assertTrue(callLog.records.isEmpty())
        assertTrue(missed.isEmpty())
        advanceTimeBy(2)
        runCurrent()
        assertEquals(ArkCallType.MISSED, callLog.records.single().type)
        assertEquals(1, missed.size)
    }

    @Test
    fun aCarrierCallFromSomeoneElseDoesNotCancelTheMissedArkRow() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        carrierRinging.tryEmit("+358 40 1234567")
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertEquals(ArkCallType.MISSED, callLog.records.single().type)
        assertEquals(1, missed.size)
    }

    @Test
    fun aHiddenCarrierCallDoesNotCancelTheMissedArkRow() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        carrierRinging.tryEmit(null)
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertEquals(ArkCallType.MISSED, callLog.records.single().type)
    }

    @Test
    fun anAnsweredArkCallWhoseMediaFailedIsHeldForTheCarrierToo() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        telecom.lastAnswer!!()
        session.moveTo(VoipCallState.Ended("media-error"))
        runCurrent()
        assertTrue(callLog.records.isEmpty())
        carrierRinging.tryEmit("+358 44 5552841")
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertTrue(callLog.records.isEmpty())
        assertTrue(missed.isEmpty())
    }

    @Test
    fun aLocalRejectIsLoggedAtOnce() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        ui.lastHandle!!.reject()
        session.moveTo(VoipCallState.Ended("local-reject"))
        runCurrent()
        assertEquals(ArkCallType.INCOMING, callLog.records.single().type)
        assertTrue(missed.isEmpty())
    }

    @Test
    fun aConnectedCallIsLoggedAtOnce() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        telecom.lastAnswer!!()
        session.moveTo(VoipCallState.InCall)
        runCurrent()
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        assertEquals(ArkCallType.INCOMING, callLog.records.single().type)
    }

    @Test
    fun aCompletingCarrierFeedStillLogsTheMissedCall() = runTest {
        // The constructor's default feed is emptyFlow(): a feed that completes
        // without a match must count as "no carrier call", not lose the row
        // (external review 2026-10-19, P3).
        val coordinator =
            coordinator(backgroundScope, FakeReach(reachable = true), carrierFeed = emptyFlow())
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        advanceTimeBy(CARRIER_FALLBACK_GRACE_MS + 1)
        runCurrent()
        assertEquals(ArkCallType.MISSED, callLog.records.single().type)
        assertEquals(1, missed.size)
    }

    @Test
    fun theGraceWaitDoesNotBlockTheNextArkCall() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        session.moveTo(VoipCallState.Idle)
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        assertEquals(2, telecom.added.size)
        assertEquals(2, telecom.added.distinct().size)
    }

    @Test fun losingTheMicrophoneDuringARingNeverAnswersSilently() = runTest {
        var granted = true
        val coordinator = coordinator(backgroundScope, FakeReach(true), hasMic = { granted })
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp"))
        runCurrent()
        granted = false
        ui.lastHandle!!.answer()
        telecom.lastAnswer!!.invoke()
        assertTrue(telecom.answered.isEmpty())
        assertFalse("answer" in session.calls)
    }

    @Test fun automaticSpeakerNeedsTelecomConfirmationAndNeverQueuesAManualChoice() = runTest {
        val coordinator = coordinator(backgroundScope, FakeReach(reachable = true))
        coordinator.onIncoming(IncomingArkCall("ARK-BBBB-BBBB", "v=0"))
        runCurrent()
        ui.lastHandle!!.answer()
        session.moveTo(VoipCallState.InCall)
        runCurrent()
        val ear = androidx.core.telecom.CallEndpointCompat.TYPE_EARPIECE
        val speaker = androidx.core.telecom.CallEndpointCompat.TYPE_SPEAKER
        val local = listOf(ear, speaker)
        telecom.report(org.jarsi.arkphone.telecom.SpeakerRoutes.ark(ear, local))
        ui.audioController!!.requestAutomaticSpeaker()
        assertEquals(listOf(ui.lastHandle!!.id), telecom.automatic)
        assertTrue(telecom.speakerRequests.isEmpty())
        assertFalse(ui.events.any { it.contains("speaker=true") })
        telecom.report(org.jarsi.arkphone.telecom.SpeakerRoutes.ark(speaker, local))
        assertTrue(ui.events.contains("audio muted=false speaker=true"))
        ui.audioController!!.applyMuted(true)
        assertTrue(ui.events.contains("audio muted=true speaker=true"))
        session.moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
    }

    @Test fun hangupFiveMillisecondsIntoRegistrationDoesNotBlockTheNextOffer() = runTest {
        val platform = DelayedTelecom()
        val sessions = mutableListOf<FakeSession>()
        val coordinator = VoipCallCoordinator(
            reachCheck = { _, _ -> ReachResult.ONLINE },
            sessionFactory = { _, _, _, _, _, _, _ -> FakeSession().also { sessions += it } },
            telecom = platform.registrar(backgroundScope),
            ui = ui,
            linksForCode = { listOf(link) },
            callLog = callLog,
            missedCalls = {},
            clock = Clock { testScheduler.currentTime },
            scope = backgroundScope,
        )
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp", callId = "first"))
        advanceTimeBy(5)
        assertEquals(listOf("add 1"), platform.events)
        sessions.single().moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
        advanceTimeBy(50)
        platform.firstControl.complete(Unit)
        platform.disconnectReply.complete(Unit)
        advanceTimeBy(950)
        assertFalse("showIncoming" in ui.events)
        coordinator.onIncoming(IncomingArkCall(link.code, "sdp", callId = "second"))
        runCurrent()
        assertEquals(2, sessions.size)
        assertEquals(listOf("notifyRinging"), sessions.last().calls)
        assertEquals(1, ui.events.count { it == "showIncoming" })
        assertEquals(1, ui.events.count { it == "openCallScreen" })
        sessions.last().moveTo(VoipCallState.Ended("peer-hangup"))
        runCurrent()
    }
}
