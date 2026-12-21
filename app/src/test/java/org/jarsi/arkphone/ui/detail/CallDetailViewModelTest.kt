package org.jarsi.arkphone.ui.detail

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.ContactsRepository
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.data.model.CallType
import org.jarsi.arkphone.data.model.ContactAppAction
import org.jarsi.arkphone.data.model.ContactDetails
import org.jarsi.arkphone.data.model.ContactMatch
import org.jarsi.arkphone.telecom.voipCallMime
import org.jarsi.arkphone.testing.FakeBlockedNumbersRepository
import org.jarsi.arkphone.testing.FakeCallLogRepository
import org.jarsi.arkphone.testing.FakeContactsRepository
import org.jarsi.arkphone.testing.FakeSimAccountRepository
import org.jarsi.arkphone.testing.FakeWhatsAppCallLogRepository
import org.jarsi.arkphone.testing.MainDispatcherRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CallDetailViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private fun entry(id: Long, number: String) = CallLogEntry(
        id = id,
        number = number,
        displayName = null,
        type = CallType.INCOMING,
        timestampMillis = id * 1_000,
        durationSeconds = 10,
    )

    private fun whatsAppEntry(id: Long, number: String, name: String?) = CallLogEntry(
        id = id,
        number = number,
        displayName = name,
        type = CallType.INCOMING,
        timestampMillis = id * 1_000,
        durationSeconds = 10,
        source = CallSource.WHATSAPP,
    )

    @Test
    fun aNameKeyShowsOnlyNumberlessWhatsAppRowsWithThatName() = runTest {
        val callLog = FakeCallLogRepository().apply {
            entries.value = listOf(
                whatsAppEntry(1, "", "Matti Meikäläinen"),
                whatsAppEntry(2, "0401234567", "Matti Meikäläinen"),
                whatsAppEntry(3, "", "Liisa"),
                entry(4, ""),
            )
        }
        val viewModel = CallDetailViewModel(
            callLog,
            FakeContactsRepository(),
            FakeBlockedNumbersRepository(),
            FakeWhatsAppCallLogRepository(),
            FakeSimAccountRepository(),
        )
        viewModel.setNameKey("Matti Meikäläinen")
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.loading || state.entries.isEmpty()) state = awaitItem()
            assertEquals(listOf(1L), state.entries.map { it.id })
            assertEquals("Matti Meikäläinen", state.displayName)
            assertFalse(state.hasNumber)
            assertFalse(state.canBlock)
        }
    }

    @Test
    fun deleteHistoryForANameKeyDeletesByNameOnly() = runTest {
        val callLog = FakeCallLogRepository()
        val whatsApp = FakeWhatsAppCallLogRepository()
        val viewModel = CallDetailViewModel(
            callLog,
            FakeContactsRepository(),
            FakeBlockedNumbersRepository(),
            whatsApp,
            FakeSimAccountRepository(),
        )
        viewModel.setNameKey("Matti Meikäläinen")
        viewModel.onDeleteHistory()
        advanceUntilIdle()
        assertEquals(listOf("Matti Meikäläinen"), whatsApp.deletedNames)
        assertEquals(emptyList<String>(), callLog.deletedNumbers)
    }

    @Test
    fun theSameNumberSharesHistoryAndStatisticsAcrossSources() = runTest {
        val log = FakeCallLogRepository().apply {
            entries.value = listOf(
                whatsAppEntry(-3, "+358 40 1960771", null).copy(type = CallType.MISSED, durationSeconds = 0),
                entry(2, "0401960771"),
                entry(1, "0409999999"),
            )
        }
        val model = CallDetailViewModel(
            log, FakeContactsRepository(), FakeBlockedNumbersRepository(),
            FakeWhatsAppCallLogRepository(), FakeSimAccountRepository(),
        )
        model.setNumber("+358 40 1960771")
        model.uiState.test {
            var state = awaitItem()
            while (state.loading) state = awaitItem()
            assertEquals(listOf(-3L, 2L), state.entries.map { it.id })
            assertEquals(2, state.stats.total)
            assertEquals(1, state.stats.missed)
            assertEquals(10L, state.stats.totalDurationSeconds)
            assertTrue(state.hasWhatsAppCalls)
        }
    }

    @Test
    fun filtersEntriesByNumberEquivalence() = runTest {
        val callLog = FakeCallLogRepository().apply {
            entries.value = listOf(
                entry(1, "+358401234567"),
                entry(2, "0401234567"),
                entry(3, "0409999999"),
            )
        }
        val viewModel = CallDetailViewModel(
            callLog,
            FakeContactsRepository(),
            FakeBlockedNumbersRepository(),
            FakeWhatsAppCallLogRepository(),
            FakeSimAccountRepository(),
        )
        viewModel.setNumber("0401234567")
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.entries.size != 2) state = awaitItem()
            assertEquals(listOf(1L, 2L), state.entries.map { it.id })
        }
    }

    @Test
    fun resolvesContactAndBlockedState() = runTest {
        val contacts = FakeContactsRepository().apply {
            matchesByNumber["0401234567"] = ContactMatch("Alice", "content://photo/1")
        }
        val blockedNumbers = FakeBlockedNumbersRepository().apply { blocked.add("0401234567") }
        val viewModel = CallDetailViewModel(FakeCallLogRepository(), contacts, blockedNumbers, FakeWhatsAppCallLogRepository(), FakeSimAccountRepository())
        viewModel.setNumber("0401234567")
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.displayName == null || !state.blocked) state = awaitItem()
            assertEquals("Alice", state.displayName)
            assertEquals("content://photo/1", state.photoUri)
            assertTrue(state.canBlock)
        }
    }

    @Test
    fun togglingBlockUpdatesTheBlockList() = runTest {
        val blockedNumbers = FakeBlockedNumbersRepository()
        val viewModel = CallDetailViewModel(
            FakeCallLogRepository(),
            FakeContactsRepository(),
            blockedNumbers,
            FakeWhatsAppCallLogRepository(),
            FakeSimAccountRepository(),
        )
        viewModel.setNumber("0401234567")
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.loading) state = awaitItem()
            viewModel.onToggleBlocked()
            while (!state.blocked) state = awaitItem()
            assertTrue("0401234567" in blockedNumbers.blocked)
        }
    }

    @Test
    fun deleteHistoryDelegatesToTheRepository() = runTest {
        val callLog = FakeCallLogRepository()
        val viewModel = CallDetailViewModel(
            callLog,
            FakeContactsRepository(),
            FakeBlockedNumbersRepository(),
            FakeWhatsAppCallLogRepository(),
            FakeSimAccountRepository(),
        )
        viewModel.setNumber("0401234567")
        viewModel.onDeleteHistory()
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.loading) state = awaitItem()
        }
        assertEquals(listOf("0401234567"), callLog.deletedNumbers)
    }

    @Test
    fun matchingVoiceActionSurvivesHistoryChangesAndClearsWithTheContact() = runTest {
        val number = "0401234567"
        val calls = FakeCallLogRepository()
        val voice = ContactAppAction(6, voipCallMime("com.whatsapp"), "Voice", whatsAppNumber = "358401234567")
        val contacts = FakeContactsRepository().apply {
            matchesByNumber[number] = ContactMatch("Alice", null, 9)
            detailsById[9] = ContactDetails(9, "Alice", null, false, appActions = listOf(voice))
        }
        val model = CallDetailViewModel(
            calls, contacts, FakeBlockedNumbersRepository(), FakeWhatsAppCallLogRepository(), FakeSimAccountRepository(),
        )
        model.setNumber(number)
        model.uiState.test {
            advanceUntilIdle()
            val initial = expectMostRecentItem()
            assertEquals(voice, initial.actions.whatsAppCall)
            assertTrue(initial.actions.connected.isEmpty())
            calls.entries.value = listOf(whatsAppEntry(1, number, null))
            advanceUntilIdle()
            assertEquals(initial.actions, expectMostRecentItem().actions)
            contacts.matchesByNumber.clear()
            model.refreshContact()
            advanceUntilIdle()
            val historyOnly = expectMostRecentItem()
            assertEquals(null, historyOnly.actions.whatsAppCall)
            assertTrue(historyOnly.hasWhatsAppCalls)
        }
    }

    @Test
    fun resumeReplacesCachedNameAndLoadsAppsThenDropsStaleContact() = runTest {
        val number = "0401234567"
        val calls = FakeCallLogRepository().apply { entries.value = listOf(entry(1, number).copy(displayName = "Old")) }
        val contacts = FakeContactsRepository()
        val model = CallDetailViewModel(
            calls, contacts, FakeBlockedNumbersRepository(), FakeWhatsAppCallLogRepository(), FakeSimAccountRepository(),
        )
        model.setNumber(number)
        model.uiState.test {
            advanceUntilIdle()
            assertEquals("Old", expectMostRecentItem().displayName)
            val action = ContactAppAction(8, "vnd.android.cursor.item/vnd.example", "Chat")
            contacts.matchesByNumber[number] = ContactMatch("New", null, 9, lookupKey = "key")
            contacts.detailsById[9] = ContactDetails(9, "New", null, false, appActions = listOf(action))
            model.refreshContact()
            advanceUntilIdle()
            val saved = expectMostRecentItem()
            assertEquals("New", saved.displayName)
            assertEquals(9L, saved.contact?.contactId)
            assertEquals(listOf(action), saved.appActions)
            contacts.matchesByNumber.clear()
            model.refreshContact()
            advanceUntilIdle()
            val unknown = expectMostRecentItem()
            assertEquals(null, unknown.contact)
            assertTrue(unknown.appActions.isEmpty())
        }
    }

    @Test
    fun aSlowPreviousLookupCannotReplaceTheNextCaller() = runTest {
        val first = CompletableDeferred<ContactMatch?>()
        val contacts = object : ContactsRepository by FakeContactsRepository() {
            override suspend fun lookupContact(number: String) =
                if (number == "12345") first.await() else ContactMatch("Second", null, 2)
        }
        val model = CallDetailViewModel(
            FakeCallLogRepository(), contacts, FakeBlockedNumbersRepository(),
            FakeWhatsAppCallLogRepository(), FakeSimAccountRepository(),
        )
        model.uiState.test {
            model.setNumber("12345")
            advanceUntilIdle()
            model.setNumber("54321")
            advanceUntilIdle()
            first.complete(ContactMatch("First", null, 1))
            advanceUntilIdle()
            assertEquals("Second", expectMostRecentItem().displayName)
        }
    }

    @Test
    fun refreshingSameNumberKeepsIdentityUntilLookupCompletes() = runTest {
        val gate = CompletableDeferred<ContactMatch?>()
        var calls = 0
        val people = object : ContactsRepository by FakeContactsRepository() {
            override suspend fun lookupContact(number: String) =
                if (++calls == 1) ContactMatch("Alice", "photo", 9) else gate.await()
        }
        val model = CallDetailViewModel(
            FakeCallLogRepository(), people, FakeBlockedNumbersRepository(),
            FakeWhatsAppCallLogRepository(), FakeSimAccountRepository(),
        )
        model.setNumber("12345")
        model.uiState.test {
            advanceUntilIdle()
            val before = expectMostRecentItem()
            assertEquals(9L, before.contact?.contactId)
            assertEquals("photo", before.photoUri)
            model.setNumber("12345")
            advanceUntilIdle()
            expectNoEvents()
            assertEquals(2, calls)
            gate.complete(null)
            advanceUntilIdle()
            assertEquals(null, expectMostRecentItem().photoUri)
        }
    }

    @Test
    fun storedSlashNumberStillLooksUpContact() = runTest {
        val contacts = FakeContactsRepository()
        contacts.matchesByNumber["030/1234567"] = ContactMatch("Alice", "photo", 9)
        val model = CallDetailViewModel(
            FakeCallLogRepository(), contacts, FakeBlockedNumbersRepository(),
            FakeWhatsAppCallLogRepository(), FakeSimAccountRepository(),
        )
        model.setNumber("030/1234567")
        model.uiState.test {
            advanceUntilIdle()
            assertEquals("Alice", expectMostRecentItem().displayName)
        }
    }
}
