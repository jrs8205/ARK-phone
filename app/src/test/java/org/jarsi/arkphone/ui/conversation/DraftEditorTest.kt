package org.jarsi.arkphone.ui.conversation

import android.app.Application
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.jarsi.arkphone.data.*
import org.jarsi.arkphone.data.model.Conversation
import org.jarsi.arkphone.data.model.Message
import org.jarsi.arkphone.data.model.MessageStatus
import org.jarsi.arkphone.messaging.AndroidScheduleDevice
import org.jarsi.arkphone.messaging.ScheduleEngine
import org.jarsi.arkphone.messaging.SmsSender
import org.jarsi.arkphone.testing.FakeBlockedNumbersRepository
import org.jarsi.arkphone.testing.FakeContactsRepository
import org.jarsi.arkphone.testing.FakeMessageNotifier
import org.jarsi.arkphone.testing.FakeMessageSharer
import org.jarsi.arkphone.testing.FakeMessagesRepository
import org.jarsi.arkphone.testing.FakeMmsSender
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.jarsi.arkphone.testing.FakeSimRepository
import org.jarsi.arkphone.testing.FakeSmsRole
import org.jarsi.arkphone.testing.FakeSmsSender
import org.jarsi.arkphone.testing.MainDispatcherRule
import org.jarsi.arkphone.ui.messages.ConversationMerger
import org.jarsi.arkphone.ui.messages.matchesConversationQuery
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class DraftEditorTest {
    @get:org.junit.Rule val main = MainDispatcherRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    // Keep DAO work on the same virtual clock as runTest and the editor's 400 ms debounce.
    private val db = Room.inMemoryDatabaseBuilder(app, ArkPhoneDatabase::class.java)
        .allowMainThreadQueries()
        .setQueryExecutor(main.dispatcher.asExecutor())
        .setTransactionExecutor(main.dispatcher.asExecutor())
        .build()
    private val dao = db.localMessages()
    private val numbers = listOf("040 1234567", "+358 41 1234567")
    private val key = recipientKey(numbers, "FI")

    @After fun close() = db.close()

    private fun TestScope.outbox() = MessageOutbox(db, { "FI" }, { 42L }, this, main.dispatcher)

    @Test
    fun keyIsOrderIndependentButNeverBasedOnLastDigitsOrOneGroupMember() {
        assertEquals(key, recipientKey(numbers.reversed() + numbers, "FI"))
        assertEquals(key, recipientKey(listOf("+358401234567", "0411234567"), "FI"))
        assertNotEquals(key, recipientKey(numbers.take(1), "FI"))
        assertNotEquals(recipientKey(listOf("+12025551234"), "FI"), recipientKey(listOf("+442025551234"), "FI"))
        assertNotEquals(recipientKey(listOf("INFO1"), "FI"), recipientKey(listOf("1"), "FI"))
    }

    @Test
    fun readingTheDraftDoesNotAdvanceTheDebounce() = runTest {
        val editor = DraftEditor(outbox())
        editor.load(numbers, null)
        val start = currentTime
        editor.change(TextFieldValue("pending"))
        advanceTimeBy(399)
        assertNull(dao.draft(key))
        assertEquals(start + 399, currentTime)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("pending", dao.draft(key)?.body)
        assertEquals(start + 400, currentTime)
    }

    @Test
    fun flushRestoresExactTextAndEndCursorAndClearingCannotResurrectIt() = runTest {
        val outbox = outbox()
        val first = DraftEditor(outbox)
        first.load(numbers, null)
        first.change(TextFieldValue(" . "))
        advanceTimeBy(200)
        assertNull(dao.draft(key))
        first.flush()
        runCurrent()
        outbox.locked { assertEquals(" . ", dao.draft(key)?.body) }
        val next = DraftEditor(outbox)
        next.load(numbers.reversed(), null)
        assertEquals(" . ", next.value.text)
        assertEquals(3, next.value.selection.start)
        next.change(TextFieldValue("stale"))
        next.change(TextFieldValue("   "))
        advanceUntilIdle()
        outbox.locked { }
        assertNull(dao.draft(key))
    }

    @Test
    fun emptyIdenticalKeepAndReplacePreserveTheRightDraft() = runTest {
        val store = outbox()
        val fresh = DraftEditor(store)
        fresh.load(numbers, "Original")
        store.locked { assertEquals("Original", dao.draft(key)?.body) }
        for (incoming in listOf(null, "Original", "Template")) {
            val editor = DraftEditor(store)
            editor.load(numbers, incoming)
            assertEquals(incoming == "Template", editor.conflict != null)
            editor.chooseAlternative(false)
            assertEquals("Original", editor.value.text)
            assertEquals("Original", dao.draft(key)?.body)
        }
        val replace = DraftEditor(store)
        replace.load(numbers, "Template")
        replace.chooseAlternative(true)
        assertEquals("Template", replace.value.text)
        store.locked { assertEquals("Template", dao.draft(key)?.body) }
    }

    @Test
    fun conflictRequiresAChoiceAndOnlyLatestEditMayBeCleared() = runTest {
        val outbox = outbox()
        dao.save(MessageDraft(key, numbers, "old", 4))
        val editor = DraftEditor(outbox)
        editor.load(numbers, "shared")
        assertEquals("shared", editor.conflict?.text)
        assertEquals("old", dao.draft(key)?.body)
        editor.chooseAlternative(true)
        advanceTimeBy(401)
        runCurrent()
        outbox.locked { assertEquals("shared", dao.draft(key)?.body) }
        val newer = MessageDraft(key, numbers, "another window", 50)
        dao.save(newer)
        editor.sent()
        assertEquals(newer, dao.draft(key))
    }

    @Test
    fun mergingKeepsUnreadAndSortsByActualActivityWithStableLocalSelection() {
        val draft = MessageDraft(key, numbers, "unique draft", 40)
        val merger = ConversationMerger()
        fun rows(threads: List<Conversation>) = merger.merge(threads, listOf(draft), emptyList(), "FI")
        val id = rows(emptyList()).single().conversation.threadId
        assertTrue(id < 0)
        assertEquals(id, rows(emptyList()).single().conversation.threadId)
        val rows = rows(listOf(
            Conversation(4, listOf("777"), "later", 50, false),
            Conversation(5, numbers.reversed(), "old", 10, true),
        ))
        assertEquals(listOf(4L, 5L), rows.map { it.conversation.threadId })
        assertTrue(rows.last().conversation.unread)
        assertEquals(40L, rows.last().conversation.timestampMillis)
        assertTrue(matchesConversationQuery(rows.last(), "Unique"))
    }

    @Test
    fun pickerUsesLocalDateRejectsGapsAndSelectsTheNextValidOverlap() {
        val zone = java.time.ZoneId.of("Europe/Helsinki")
        val spring = java.time.LocalDate.of(2026, 3, 29).toEpochDay()
        val fall = java.time.LocalDate.of(2026, 10, 25).toEpochDay()
        assertNull(scheduledInstant(spring, 3, 30, zone, 0))
        val first = java.time.Instant.parse("2026-10-25T00:30:00Z").toEpochMilli()
        assertEquals(first, scheduledInstant(fall, 3, 30, zone, 0))
        assertEquals(first + 3_600_000, scheduledInstant(fall, 3, 30, zone, first))
        assertNull(scheduledInstant(fall, 3, 30, zone, first + 3_600_000))
    }

    @Test
    fun stayingInConversationAfterSendDoesNotRecreateDraftAndFailedStartKeepsIt() = runTest {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val store = MessageOutbox(db, { "FI" }, { 42L }, scope, main.dispatcher)
            val role = FakeSmsRole(true)
            val sims = FakeSimRepository()
            val device = AndroidScheduleDevice(
                app, FakePermissionChecker(), role, sims,
            )
            var success = false
            val sms = object : SmsSender by FakeSmsSender() {
                override suspend fun send(address: String, body: String) =
                    if (success) android.net.Uri.parse("content://sms/42") else null
            }
            val engine = ScheduleEngine(store, sms, device)
            val composer = MessageComposer(store, engine, device, sims)
            val repo = FakeMessagesRepository()
            repo.recipientsByThread[3L] = listOf("0401234567")
            val model = ConversationViewModel(
                repo, FakeContactsRepository(),
                FakeBlockedNumbersRepository(), sms,
                FakeMmsSender(), role, FakeMessageSharer(),
                FakeMessageNotifier(), composer,
            )
            val draft = composer.draft
            draft.load(repo.recipientsByThread.getValue(3L), null)
            model.open(3L)
            model.uiState.first { !it.loading }
            draft.change(TextFieldValue("."))
            model.onSendText(".")
            scope.coroutineContext.job.children.toList().joinAll()
            assertEquals(".", dao.draft(draft.key)?.body)
            assertEquals(".", draft.value.text)
            success = true
            model.onSendText(".")
            scope.coroutineContext.job.children.toList().joinAll()
            draft.flush()
            assertNull(dao.draft(draft.key))
            assertEquals("", draft.value.text)
            model.viewModelScope.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun losingTheSimRegionDoesNotStrandLocalRowsOrMatchBySuffix() = runTest {
        val members = listOf("040 1234567")
        val key = recipientKey(members, "FI")
        val draft = MessageDraft(key, members, "saved", 20)
        dao.save(draft)
        val outbox = MessageOutbox(db, { "US" }, { 42L }, this, main.dispatcher)
        val editor = DraftEditor(outbox)
        editor.load(listOf("0401234567"), null)
        assertEquals("saved", editor.value.text)
        val thread = Conversation(123, members, "last", 30, true)
        val merged = ConversationMerger().merge(listOf(thread), listOf(draft), emptyList(), "US")
        assertTrue(merged.single().hasDraft)
        assertEquals(key, merged.single().recipientKey)
        val sms = ScheduledSms(key, members.single(), "queued", 400, 7, "other", 1)
        assertTrue(ConversationMerger().merge(listOf(thread), emptyList(), listOf(sms), "US").single().hasSchedules)
        assertEquals(2, ConversationMerger().merge(
            listOf(thread.copy(addresses = listOf("+14401234567"))), listOf(draft), emptyList(), "US",
        ).size)
    }

    @Test
    fun anotherWindowSentTheOldTextAndTheNextEditIsSaved() = runTest {
        val store = outbox()
        dao.save(MessageDraft(key, numbers, "old", 1))
        val first = DraftEditor(store)
        val second = DraftEditor(store)
        first.load(numbers, null)
        second.load(numbers, null)
        second.change(TextFieldValue("sent"))
        second.flush()
        second.sent()
        assertNull(dao.draft(key))
        first.change(TextFieldValue("x"))
        first.flush()
        store.locked {
            assertFalse(first.error)
            assertEquals("x", dao.draft(key)?.body)
        }
    }

    private fun composer(store: MessageOutbox): MessageComposer {
        val sims = FakeSimRepository()
        val device = AndroidScheduleDevice(app, FakePermissionChecker(), FakeSmsRole(true), sims)
        return MessageComposer(store, ScheduleEngine(store, FakeSmsSender(), device), device, sims)
    }

    @Test
    fun resumeAdoptsTheOtherEditorsDraftAndCanSendIt() = runTest {
        val store = outbox()
        val first = composer(store)
        val second = DraftEditor(store)
        first.draft.load(numbers, null)
        second.load(numbers, null)
        second.change(TextFieldValue(" b "))
        second.flush()
        store.locked { }
        first.resume()
        runCurrent()
        store.locked { }
        assertEquals(" b ", first.draft.value.text)
        assertEquals(3, first.draft.value.selection.start)
        first.draft.sent()
        assertNull(dao.draft(key))
    }

    @Test
    fun refusedWriteAdoptsNewerRowAndFurtherEditsWork() = runTest {
        val store = outbox()
        val editor = DraftEditor(store)
        editor.load(numbers, null)
        val newer = MessageDraft(key, numbers, "newer", 50)
        dao.save(newer)
        editor.change(TextFieldValue("outdated"))
        editor.flush()
        store.locked { }
        assertEquals(newer, dao.draft(key))
        assertEquals("newer", editor.value.text)
        assertFalse(editor.error)
        editor.change(TextFieldValue("edited"))
        editor.flush()
        store.locked { assertEquals("edited", dao.draft(key)?.body) }
    }

    @Test
    fun resumeKeepsAnEditWaitingForDebounce() = runTest {
        val store = outbox()
        val first = composer(store)
        first.draft.load(numbers, null)
        first.draft.change(TextFieldValue("typing"))
        first.resume()
        runCurrent()
        store.locked { }
        assertEquals("typing", first.draft.value.text)
        first.draft.flush()
        store.locked { assertEquals("typing", dao.draft(key)?.body) }
    }

    private fun deletionModel(repo: FakeMessagesRepository, composer: MessageComposer) =
        ConversationViewModel(repo, FakeContactsRepository(), FakeBlockedNumbersRepository(), FakeSmsSender(),
            FakeMmsSender(), FakeSmsRole(true), FakeMessageSharer(), FakeMessageNotifier(), composer)

    @Test
    fun refusedAndThrowingDeletesShowTheSameFailureAndStayOpen() = runTest {
        val controller = composer(outbox())
        val expected = org.jarsi.arkphone.R.string.conversation_delete_failed
        for (throws in listOf(false, true)) {
            controller.error = null
            controller.delete({ emptyList() }, {
                if (throws) throw SecurityException()
                false
            }) { fail("A failed delete must leave the conversation open") }
            advanceUntilIdle()
            assertEquals(expected, controller.error)
            assertFalse(controller.draft.busy)
        }
    }

    @Test
    fun threadWithoutRecipientsIsDeletedWithoutAReadyEditor() = runTest {
        val repo = FakeMessagesRepository()
        val controller = composer(outbox())
        val model = deletionModel(repo, controller)
        try {
            model.open(9L)
            model.uiState.first { !it.loading }
            assertFalse(controller.draft.ready)
            var left = false
            model.onDeleteConversation { left = true }
            advanceUntilIdle()
            assertEquals(listOf(9L), repo.deletedThreads)
            assertTrue(left)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun deletingDuringInitialLoadAlsoRetiresTheKnownRecipientsSchedule() = runTest {
        val repo = FakeMessagesRepository()
        val store = outbox()
        val address = "0401234567"
        val members = listOf(address)
        repo.recipientsByThread[9L] = members
        val sms = ScheduledSms(recipientKey(members, "FI"), address, ".", 2000, 7, "here", 1)
        dao.insert(sms)
        val controller = composer(store)
        val model = deletionModel(repo, controller)
        try {
            var left = false
            model.open(9L)
            assertFalse(controller.draft.ready)
            model.onDeleteConversation { left = true }
            coroutineContext.job.children.toList().joinAll()
            assertEquals(listOf(9L), repo.deletedThreads)
            assertTrue(left)
            assertNull(dao.get(sms.id))
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun failedStartWhileTypingKeepsTheNextDraftAndOffersTheUnsentText() = runTest {
        val store = outbox()
        val role = FakeSmsRole(true)
        val sims = FakeSimRepository()
        val device = AndroidScheduleDevice(app, FakePermissionChecker(), role, sims)
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val sms = object : SmsSender by FakeSmsSender() {
            override suspend fun send(address: String, body: String): android.net.Uri? {
                entered.complete(Unit)
                release.await()
                return null
            }
        }
        val controller = MessageComposer(store, ScheduleEngine(store, sms, device), device, sims)
        val repo = FakeMessagesRepository()
        repo.recipientsByThread[3L] = listOf("0401234567")
        val model = ConversationViewModel(repo, FakeContactsRepository(), FakeBlockedNumbersRepository(), sms,
            FakeMmsSender(), role, FakeMessageSharer(), FakeMessageNotifier(), controller)
        val draft = controller.draft
        try {
            draft.load(repo.recipientsByThread.getValue(3L), null)
            model.open(3L)
            model.uiState.first { !it.loading }
            draft.change(TextFieldValue("original"))
            model.onSendText("original")
            entered.await()
            draft.change(TextFieldValue("next"))
            draft.flush()
            store.locked { }
            release.complete(Unit)
            coroutineContext.job.children.toList().joinAll()
            assertEquals("next", draft.value.text)
            assertEquals("next", dao.draft(draft.key)?.body)
            assertEquals("original", draft.conflict?.text)
            assertTrue(draft.conflict?.unsent == true)
            draft.chooseAlternative(true)
            store.locked { assertEquals("original", dao.draft(draft.key)?.body) }
        } finally {
            release.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun anOldDebounceCannotBringBackTextAfterTheOtherWindowSends() = runTest {
        val store = outbox()
        dao.save(MessageDraft(key, numbers, "old", 1))
        val first = DraftEditor(store)
        val second = DraftEditor(store)
        first.load(numbers, null)
        second.load(numbers, null)
        first.change(TextFieldValue("pending"))
        second.sent()
        first.flush()
        store.locked { }
        assertNull(dao.draft(key))
        assertEquals("", first.value.text)
        assertFalse(first.error)
    }

    @Test
    fun sendingDuringARefusedFlushNeverClearsAnotherWindowsDraft() = runTest {
        val store = outbox()
        val editor = DraftEditor(store)
        editor.load(numbers, null)
        val start = currentTime
        editor.change(TextFieldValue("mine"))
        val newer = MessageDraft(key, numbers, "other window", 90)
        dao.save(newer)
        assertEquals(start, currentTime)
        assertEquals("mine", editor.value.text)
        editor.beginSend()
        store.locked { }
        editor.sent()
        assertEquals(newer, dao.draft(key))
        assertEquals(newer.body, editor.value.text)
    }

    @Test
    fun deletingAnSmsOnlyThreadUsesItsAddressWhenMembershipIsMissing() = runTest {
        deleteWithoutMembership(isMms = false)
    }

    @Test
    fun deletingAnUnresolvedMmsThreadDoesNotCancelItsSendersPrivateSchedule() = runTest {
        deleteWithoutMembership(isMms = true)
    }

    private suspend fun TestScope.deleteWithoutMembership(isMms: Boolean) {
        val repo = FakeMessagesRepository()
        val address = "0401234567"
        val sms = ScheduledSms(recipientKey(listOf(address), "FI"), address, ".", 2000, 7, "here", 1)
        dao.insert(sms)
        repo.messagesByThread[9L] = kotlinx.coroutines.flow.MutableStateFlow(listOf(
            Message(1, 9L, isMms, address, "earlier", 3, true, MessageStatus.NONE, 7),
        ))
        val controller = composer(outbox())
        val model = deletionModel(repo, controller)
        try {
            model.open(9L)
            model.uiState.first { !it.loading }
            assertFalse(controller.draft.ready)
            assertEquals(!isMms, model.hasSchedulesForDeletion())
            var left = false
            model.onDeleteConversation { left = true }
            coroutineContext.job.children.toList().joinAll()
            assertTrue(left)
            assertEquals(listOf(9L), repo.deletedThreads)
            assertEquals(if (isMms) sms else null, dao.get(sms.id))
        } finally {
            model.viewModelScope.cancel()
        }
    }
}
