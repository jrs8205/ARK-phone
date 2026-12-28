package org.jarsi.arkphone.ui.incall

import android.telecom.Call
import app.cash.turbine.test
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.CallType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runCurrent
import org.jarsi.arkphone.looks.CallerMatch
import org.jarsi.arkphone.looks.LookContact
import org.jarsi.arkphone.looks.LoadedLook
import org.junit.Assert.assertNull
import org.jarsi.arkphone.telecom.CallController
import org.jarsi.arkphone.telecom.CallHandle
import org.jarsi.arkphone.telecom.CallStatus
import org.jarsi.arkphone.telecom.DisconnectError
import org.jarsi.arkphone.testing.FakeCallLogRepository
import org.jarsi.arkphone.testing.FakeSimAccountRepository
import org.jarsi.arkphone.testing.MainDispatcherRule
import org.jarsi.arkphone.util.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

private class TestCallHandle(
    override var telecomState: Int = Call.STATE_RINGING,
    override val simAccountId: String? = null,
    override val id: String = "call-1",
    override val number: String? = "0401234567",
    override var canIdentify: Boolean = true,
    override val linkedNumbers: List<String> = emptyList(),
    override val viaArkCall: Boolean = false,
) : CallHandle {
    override val displayName: String? = null
    override val connectTimeMillis = 0L
    override var disconnectError: DisconnectError? = null
    var answered = false
    var rejected = false
    override fun answer() { answered = true }
    override fun reject() { rejected = true }
    override fun disconnect() {}
    override fun hold() {}
    override fun unhold() {}
    override fun playDtmf(digit: Char) {}
    override fun stopDtmf() {}
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class InCallViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun freshScreenReadsThePrimaryCallsDigitsAndForgetsThemAfterRemoval() = runTest {
        val controller = CallController()
        controller.onCallAdded(TestCallHandle(telecomState = Call.STATE_ACTIVE))
        val first = viewModel(controller)
        first.uiState.test {
            while (awaitItem().call == null) { }
            first.onDtmf('7')
            while (awaitItem().dtmfDigits != "7") { }
            cancelAndIgnoreRemainingEvents()
        }
        val next = viewModel(controller)
        next.uiState.test {
            while (awaitItem().dtmfDigits != "7") { }
            next.onToggleKeypad()
            var state = awaitItem()
            while (!state.showKeypad) state = awaitItem()
            assertEquals("7", state.dtmfDigits)
            controller.onCallRemoved("call-1")
            while (state.call?.status != CallStatus.DISCONNECTED) state = awaitItem()
            assertEquals("", state.dtmfDigits)
        }
    }

    private val clock = Clock { 100_000L }
    private val silencedCalls = mutableListOf<String>()
    private val sentMessages = mutableListOf<Pair<String, String>>()
    private val sentMessageSims = mutableListOf<String?>()
    private val toasts = mutableListOf<Int>()

    private fun viewModel(
        controller: CallController,
        contacts: suspend (String) -> CallerMatch? = { null },
        callLog: FakeCallLogRepository = FakeCallLogRepository(),
        smsSucceeds: Boolean = true,
    ) = InCallViewModel(
        controller,
        { numbers -> contacts(numbers.first()) },
        callLog,
        FakeSimAccountRepository(),
        clock,
        { info -> silencedCalls.add(info.id) },
        { number, message, simAccountId ->
            sentMessages.add(number to message)
            sentMessageSims.add(simAccountId)
            smsSucceeds
        },
        { resId -> toasts.add(resId) },
        mainDispatcherRule.dispatcher,
    )

    private fun caller(name: String = "Alice", load: suspend () -> LoadedLook? = { null }) =
        CallerMatch(LookContact(23, "key", listOf(1), listOf("0401234567"), name, "content://photo/1"), load)

    @Test
    fun slowLookupDoesNotBlockAnswerAndLatePictureCannotCrossCallsEvenWithTheSameNumber() = runTest {
        val controller = CallController()
        val handle = TestCallHandle()
        controller.onCallAdded(handle)
        val ready = CompletableDeferred<Unit>()
        val image = CompletableDeferred<Unit>()
        var queries = 0
        val vm = viewModel(controller, contacts = {
            if (++queries == 1) {
                ready.await()
                caller { withContext(NonCancellable) { image.await() }; LoadedLook("meri", null) }
            } else caller("Bob") { LoadedLook("minttu", null) }
        })
        vm.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            assertNull(state.look)
            vm.onAnswer()
            assertTrue(handle.answered)
            ready.complete(Unit)
            while (state.callerContactId == null) state = awaitItem()
            assertNull(state.look)
            controller.onCallAdded(TestCallHandle(id = "second", viaArkCall = true))
            controller.onCallRemoved("call-1")
            while (state.call?.id != "second") state = awaitItem()
            assertTrue(state.callerDisplayName != "Alice")
            while (state.look == null) state = awaitItem()
            assertEquals("Bob", state.callerDisplayName)
            assertEquals("minttu", state.look?.color)
            image.complete(Unit)
            runCurrent()
            assertEquals("minttu", vm.uiState.value.look?.color)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun historyCannotHoldUpTheLookOrFollowTheSecondCall() = runTest {
        val controller = CallController()
        val first = TestCallHandle(Call.STATE_ACTIVE)
        controller.onCallAdded(first)
        val delayed = CompletableDeferred<Unit>()
        val history = object : FakeCallLogRepository() {
            override fun callLog() = kotlinx.coroutines.flow.flow {
                if (callLogCollections++ == 0) withContext(NonCancellable) { delayed.await() }
                emit(listOf(CallLogEntry(9, "0401234567", null, CallType.OUTGOING, 55_000L, 10)))
            }
        }
        val vm = viewModel(controller, contacts = { number ->
            if (number == first.number) caller { LoadedLook("meri", null) } else caller("Bob")
        }, callLog = history)
        vm.uiState.test {
            var state = awaitItem()
            while (state.look == null) state = awaitItem()
            assertNull(state.lastCalledMillis)
            controller.onCallAdded(TestCallHandle(id = "waiting", number = "0404444444"))
            runCurrent()
            assertEquals(first.id, vm.uiState.value.call?.id)
            assertEquals("meri", vm.uiState.value.look?.color)
            controller.onCallRemoved(first.id)
            while (state.callerDisplayName != "Bob") state = awaitItem()
            assertEquals("waiting", state.call?.id)
            assertNull(state.look)
            delayed.complete(Unit)
            runCurrent()
            assertNull(vm.uiState.value.lastCalledMillis)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun lateCommonOwnerEnablesTheLookForAllLinksWhileAnAmbiguousCallKeepsItsNumber() = runTest {
        val controller = CallController()
        val numbers = listOf("0401234567", "0409876543")
        val call = TestCallHandle(viaArkCall = true, canIdentify = false, linkedNumbers = numbers)
        controller.onCallAdded(call)
        val seen = mutableListOf<List<String>>()
        val vm = InCallViewModel(controller, { links ->
            seen += links
            caller { LoadedLook("meri", null) }
        }, FakeCallLogRepository(), FakeSimAccountRepository(), clock, {}, { _, _, _ -> true }, {},
            mainDispatcherRule.dispatcher)
        vm.uiState.test {
            runCurrent()
            assertEquals(call.number, vm.uiState.value.call?.number)
            assertTrue(seen.isEmpty())
            call.canIdentify = true
            controller.onCallChanged()
            runCurrent()
            assertEquals(listOf(numbers), seen)
            assertEquals("meri", vm.uiState.value.look?.color)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun presentationChangeClearsIdentityAndHiddenOrUnknownCallsSkipLookup() = runTest {
        val controller = CallController()
        val handle = TestCallHandle()
        controller.onCallAdded(handle)
        var queries = 0
        val vm = viewModel(controller, contacts = { queries++; caller { LoadedLook("meri", null) } })
        vm.uiState.test {
            var state = awaitItem()
            while (state.look == null) state = awaitItem()
            handle.canIdentify = false
            controller.onCallChanged()
            do { state = awaitItem() } while (state.call?.canIdentify != false)
            assertNull(state.look)
            assertNull(state.callerContactId)
            controller.onCallRemoved(handle.id)
            controller.onCallAdded(TestCallHandle(id = "unknown", number = null))
            runCurrent()
            assertNull(vm.uiState.value.look)
            assertEquals(1, queries)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun bothTransportsAndDirectionsKeepTheLookWhenConnectedAndDropItForAnUnmatchedCaller() = runTest {
        for (ark in listOf(false, true)) for (initial in listOf(Call.STATE_RINGING, Call.STATE_DIALING)) {
            val controller = CallController()
            val handle = TestCallHandle(initial, viaArkCall = ark)
            controller.onCallAdded(handle)
            val vm = viewModel(controller, contacts = {
                if (it == handle.number) caller { LoadedLook("meri", null) } else null
            })
            vm.uiState.test {
                var state = awaitItem()
                while (state.look == null) state = awaitItem()
                handle.telecomState = Call.STATE_ACTIVE
                controller.onCallChanged()
                while (state.call?.status != CallStatus.ACTIVE) state = awaitItem()
                assertEquals("meri", state.look?.color)
                controller.onCallRemoved(handle.id)
                controller.onCallAdded(TestCallHandle(id = "shared", number = "0405550000", viaArkCall = ark))
                while (state.call?.id != "shared" || state.knownCaller) state = awaitItem()
                assertNull(state.callerContactId)
                assertNull(state.look)
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    @Test
    fun exposesPrimaryCall() = runTest {
        val controller = CallController()
        val handle = TestCallHandle()
        controller.onCallAdded(handle)
        val viewModel = viewModel(controller)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            assertEquals(CallStatus.RINGING, state.call?.status)
        }
    }

    @Test
    fun answerActsOnPrimaryCall() = runTest {
        val controller = CallController()
        val handle = TestCallHandle()
        controller.onCallAdded(handle)
        val viewModel = viewModel(controller)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            viewModel.onAnswer()
            assertTrue(handle.answered)
        }
    }

    @Test
    fun keepsTheDisconnectErrorAfterTelecomRemovesTheCall() = runTest {
        val controller = CallController()
        val handle = TestCallHandle(telecomState = Call.STATE_DIALING)
        controller.onCallAdded(handle)
        val viewModel = viewModel(controller)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            handle.telecomState = Call.STATE_DISCONNECTED
            handle.disconnectError = DisconnectError(
                label = "Radio pois käytöstä",
                description = "Poista lentokonetila käytöstä.",
            )
            controller.onCallChanged()
            controller.onCallRemoved(handle.id)
            while (state.call?.disconnectError == null) state = awaitItem()
            assertEquals(CallStatus.DISCONNECTED, state.call?.status)
            assertEquals("Radio pois käytöstä", state.call?.disconnectError?.label)
        }
    }

    @Test
    fun exposesCallerPhotoFromContactLookup() = runTest {
        val controller = CallController()
        controller.onCallAdded(TestCallHandle())
        val viewModel = viewModel(controller, contacts = { caller() })
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.callerPhotoUri == null) state = awaitItem()
            assertEquals("content://photo/1", state.callerPhotoUri)
            assertTrue(state.knownCaller)
        }
    }

    @Test
    fun silenceStopsTheRingWithoutRejecting() = runTest {
        val controller = CallController()
        val handle = TestCallHandle()
        controller.onCallAdded(handle)
        val viewModel = viewModel(controller)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            viewModel.onSilence()
            assertEquals(listOf("call-1"), silencedCalls)
            assertEquals(false, handle.rejected)
        }
    }

    @Test
    fun rejectWithMessageSendsTheSmsAndRejects() = runTest {
        val controller = CallController()
        val handle = TestCallHandle()
        controller.onCallAdded(handle)
        val viewModel = viewModel(controller)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            viewModel.onRejectWithMessage("Soitan kohta.")
            assertEquals(listOf("0401234567" to "Soitan kohta."), sentMessages)
            assertTrue(handle.rejected)
            assertTrue(toasts.isEmpty())
        }
    }

    @Test
    fun rejectMessageRidesTheCallsSim() = runTest {
        val controller = CallController()
        val handle = TestCallHandle(simAccountId = "sim-2")
        controller.onCallAdded(handle)
        val viewModel = viewModel(controller)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            viewModel.onRejectWithMessage("Soitan kohta.")
            assertEquals(listOf<String?>("sim-2"), sentMessageSims)
        }
    }

    @Test
    fun failedRejectMessageStillRejectsAndReportsTheFailure() = runTest {
        val controller = CallController()
        val handle = TestCallHandle()
        controller.onCallAdded(handle)
        val viewModel = viewModel(controller, smsSucceeds = false)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            viewModel.onRejectWithMessage("Soitan kohta.")
            assertTrue(handle.rejected)
            assertEquals(listOf(R.string.incall_reject_message_failed), toasts)
        }
    }

    @Test
    fun contactNameFromTheLookupBacksUpTheTelecomName() = runTest {
        // On API 26–29 telecom never provides the contact name, so the
        // screen falls back to the name resolved from the contacts lookup.
        val controller = CallController()
        controller.onCallAdded(TestCallHandle())
        val viewModel = viewModel(controller, contacts = { caller() })
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.callerDisplayName == null) state = awaitItem()
            assertEquals("Alice", state.callerDisplayName)
        }
    }

    @Test
    fun callInfoSurvivesRemovalUntilTheScreenCloses() = runTest {
        val controller = CallController()
        controller.onCallAdded(TestCallHandle())
        val viewModel = viewModel(controller)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.call == null) state = awaitItem()
            controller.onCallRemoved("call-1")
            while (state.call?.status != CallStatus.DISCONNECTED) state = awaitItem()
            assertEquals("0401234567", state.call?.number)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun unknownCallerAndLastCallAreExposed() = runTest {
        val controller = CallController()
        controller.onCallAdded(TestCallHandle())
        val callLog = FakeCallLogRepository().apply {
            entries.value = listOf(
                CallLogEntry(
                    id = 9,
                    number = "0401234567",
                    displayName = null,
                    type = CallType.OUTGOING,
                    timestampMillis = 55_000L,
                    durationSeconds = 10,
                ),
            )
        }
        val viewModel = viewModel(controller, callLog = callLog)
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.lastCalledMillis == null) state = awaitItem()
            assertEquals(55_000L, state.lastCalledMillis)
            assertEquals(false, state.knownCaller)
        }
    }
}
