package org.jarsi.arkphone.messaging

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.*
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.testing.FakeSimRepository
import org.jarsi.arkphone.testing.FakeSmsSender
import org.jarsi.arkphone.ui.conversation.DraftEditor
import org.jarsi.arkphone.ui.conversation.MessageComposer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduleEngineTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, ArkPhoneDatabase::class.java).allowMainThreadQueries().build()
    private val dao = db.localMessages()
    private var now = 1_000L
    private val store = MessageOutbox(db, { "FI" }, { now }, CoroutineScope(Dispatchers.IO), Dispatchers.IO)
    private val alerts = mutableListOf<ScheduledSms>()
    private val sent = mutableListOf<ScheduledSms>()
    private var active = true
    private var exact = true
    private var reject = false
    private var crash = false
    private val providerChanges = mutableListOf<Pair<Long?, ProviderResult>>()
    private val armed = mutableListOf<Long>()
    private val device = object : ScheduleDevice {
        override fun installation() = "here"
        override fun exactAllowed() = exact
        override suspend fun canSend(subscriptionId: Int) = active && subscriptionId == 7
        override fun arm(row: ScheduledSms, at: Long) {
            if (reject) throw SecurityException()
            armed += at
        }
        override fun disarm(row: ScheduledSms) {}
        override fun notifyUser(row: ScheduledSms) { alerts += row }
        override fun dismiss(row: ScheduledSms) {}
        override fun interruptedProviderId(row: ScheduledSms): Long? = null
        override fun provider(row: ScheduledSms, result: ProviderResult) {
            providerChanges += row.providerId to result
        }
    }
    private val sender = object : SmsSender by FakeSmsSender() {
        override suspend fun sendScheduled(row: ScheduledSms, prepare: suspend (Long, Int) -> Unit) {
            prepare(42, 2)
            sent += row
            if (crash) error("uncertain")
        }
    }
    private val engine = ScheduleEngine(store, sender, device)
    private val sms = ScheduledSms("key", "0401234567", ".", 2_000, 7, "here", 1_000)

    @After fun close() { store.scope.cancel(); db.close() }

    @Test
    fun simRules() {
        fun sim(id: Int) = SimCard(id, id, null, null, null, null, false)
        val both = listOf(sim(2), sim(7))
        assertEquals(7, scheduleSim(listOf(sim(7)), -1))
        assertEquals(7, scheduleSim(both, 7))
        assertNull(scheduleSim(both, -1))
        assertNull(scheduleSim(both, 3))
        assertNull(scheduleSim(emptyList(), 7))
    }

    @Test
    fun alarmBootAndSendNowRaceThroughOneClaimAndAllPartsMustSucceed() = runTest {
        dao.insert(sms)
        now = sms.dueAt
        val start = CompletableDeferred<Unit>()
        val jobs = List(12) {
            launch(Dispatchers.Default) {
                start.await()
                if (it % 2 == 0) engine.reconcile() else engine.sendNow(sms.id, sms.revision)
            }
        }
        start.complete(Unit)
        jobs.joinAll()
        assertEquals(1, sent.size)
        val claim = sent.single()
        assertEquals(7, claim.subscriptionId)
        engine.part(claim.id, claim.revision, 42, 1, true)
        engine.part(claim.id, claim.revision, 42, 1, true)
        assertEquals(ScheduleState.SUBMITTED, dao.get(sms.id)?.state)
        engine.part(claim.id, claim.revision, 42, 0, true)
        assertNull(dao.get(sms.id))
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun earlierPartFailureIsVisibleOnceEvenIfLastPartSucceeded() = runTest {
        dao.insert(sms)
        engine.sendNow(sms.id, 1)
        val row = sent.single()
        engine.part(row.id, row.revision, 42, 1, true)
        repeat(2) { engine.part(row.id, row.revision, 42, 0, false) }
        assertEquals(ScheduleState.FAILED, alerts.single().state)
        assertEquals(ScheduleState.FAILED, dao.get(row.id)?.state)
    }

    @Test
    fun exactlyOneHourIsEligibleButOneMillisecondMoreRequiresAction() = runTest {
        dao.insert(sms)
        dao.insert(sms.copy(id = "late", dueAt = sms.dueAt - 1))
        now = sms.dueAt + 3_600_000
        repeat(2) { engine.reconcile() }
        assertEquals(sms.id, sent.single().id)
        assertEquals(ScheduleState.OVERDUE, alerts.single().state)
        assertEquals("late", alerts.single().id)
    }

    @Test
    fun missingSimNeverFallsBackAndUnknownIsNotAutomaticallyRetried() = runTest {
        dao.insert(sms)
        active = false
        now = sms.dueAt
        engine.reconcile()
        assertTrue(sent.isEmpty())
        assertEquals(ScheduleState.FAILED, alerts.single().state)
        active = true
        crash = true
        engine.sendNow(sms.id, alerts.single().revision)
        engine.reconcile()
        assertEquals(1, sent.size)
        assertEquals(ScheduleState.UNKNOWN, alerts.last().state)
        assertEquals(ScheduleState.UNKNOWN, dao.get(sms.id)?.state)
    }

    @Test
    fun restoredAndInterruptedRowsNeverDispatchOnStartup() = runTest {
        dao.insert(sms.copy(installation = "elsewhere"))
        dao.insert(sms.copy(id = "claimed", state = ScheduleState.CLAIMED))
        dao.insert(sms.copy(id = "submitted", state = ScheduleState.SUBMITTED))
        now = 3_000_000L
        repeat(2) { engine.reconcile() }
        assertTrue(sent.isEmpty())
        assertEquals(3, alerts.size)
        assertEquals(ScheduleState.RESTORED, dao.get(sms.id)?.state)
        assertEquals(2, alerts.count { it.state == ScheduleState.UNKNOWN })
    }

    @Test
    fun rejectedAlarmRollsBackAndSuccessfulSaveConsumesOnlyItsDraft() = runTest {
        val draft = MessageDraft("key", listOf(sms.address), ".", 1)
        dao.save(draft)
        reject = true
        assertFalse(engine.save(sms, null) { true })
        assertEquals(draft, dao.draft("key"))
        assertNull(dao.get(sms.id))
        reject = false
        assertTrue(engine.save(sms, null) { true })
        assertNull(dao.draft("key"))
        assertFalse(engine.save(sms.copy(dueAt = now), sms))
        assertTrue(engine.save(sms.copy(body = "new"), sms))
        engine.sendNow(sms.id, 1)
        assertTrue(sent.isEmpty())
        assertEquals("new", dao.get(sms.id)?.body)
        engine.cancel(sms.id, 2)
        assertNull(dao.get(sms.id))
    }

    @Test
    fun deleteRefusalKeepsEverythingAndSuccessClearsEvenLocalOnlyRows() = runTest {
        dao.save(MessageDraft("key", listOf(sms.address), ".", 1))
        dao.insert(sms)
        assertFalse(engine.delete("key") { false })
        assertNotNull(dao.draft("key"))
        assertNotNull(dao.get(sms.id))
        assertTrue(engine.delete("key") { true })
        assertNull(dao.draft("key"))
        assertTrue(dao.schedules().first().isEmpty())
    }

    @Test
    fun revokedAccessOnlyHoldsFutureAlarmsAndAnEditInvalidatesTheOldAlarm() = runTest {
        dao.insert(sms)
        exact = false
        now = sms.dueAt - 1
        engine.reconcile()
        assertTrue(sent.isEmpty())
        assertTrue(armed.isEmpty())
        assertEquals(ScheduleState.PENDING, dao.get(sms.id)?.state)
        exact = true
        engine.reconcile()
        assertEquals(listOf(sms.dueAt), armed)
        assertTrue(engine.save(sms.copy(dueAt = 3_000), sms))
        engine.reconcile()
        assertTrue(sent.isEmpty())
        now = 3_000
        engine.reconcile()
        assertEquals(1, sent.size)
    }

    @Test
    fun restoredRequiresExplicitLocalSimAndUserAction() = runTest {
        dao.insert(sms.copy(installation = "old", subscriptionId = 3))
        engine.reconcile()
        val restored = alerts.single()
        engine.sendNow(restored.id, restored.revision)
        assertTrue(sent.isEmpty())
        engine.sendNow(restored.id, restored.revision, 7)
        assertEquals(7, sent.single().subscriptionId)
        assertEquals("here", sent.single().installation)
    }

    @Test
    fun aLateReportCannotFinishTheUsersNewAttempt() = runTest {
        dao.insert(sms)
        engine.sendNow(sms.id, sms.revision)
        val old = sent.single()
        now += 1_000_000L
        engine.reconcile()
        val uncertain = alerts.single()
        assertEquals(ScheduleState.UNKNOWN, uncertain.state)
        engine.sendNow(uncertain.id, uncertain.revision)
        // Explicit retry replaces the old attempt, unlike cancellation.
        assertEquals(listOf(42L to ProviderResult.REMOVE), providerChanges)
        engine.part(old.id, old.revision, 42, 0, false)
        assertEquals(2, sent.size)
        assertEquals(ScheduleState.SUBMITTED, dao.get(sms.id)?.state)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun aDebouncedEditCannotReturnAfterMultiSelectDeletion() = runTest {
        // Only this test needs deletion to finish with a debounce still pending.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val localDb = Room.inMemoryDatabaseBuilder(app, ArkPhoneDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(dispatcher.asExecutor())
            .setTransactionExecutor(dispatcher.asExecutor())
            .build()
        try {
            val local = MessageOutbox(localDb, { "FI" }, { now }, this, dispatcher)
            val draft = DraftEditor(local)
            draft.load(listOf(sms.address), null)
            val start = currentTime
            draft.change(androidx.compose.ui.text.input.TextFieldValue("."))
            runCurrent()
            val engine = ScheduleEngine(local, sender, device)
            assertTrue(engine.delete(draft.key) { true })
            assertEquals(start, currentTime)
            draft.flush()
            runCurrent()
            assertNull(local.dao.draft(draft.key))
        } finally {
            localDb.close()
        }
    }

    @Test
    fun scheduleFlushesEditorAndClearsBothOnlyAfterSuccessfulRegistration() = runTest {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val local = MessageOutbox(db, { "FI" }, { now }, scope, Dispatchers.IO)
            val controller = MessageComposer(
                local, ScheduleEngine(local, sender, device), device, FakeSimRepository(),
            )
            val editor = controller.draft
            editor.load(listOf(sms.address), null)
            val load = launch(start = CoroutineStart.UNDISPATCHED) { controller.open(listOf(sms.address), null, null) }
            editor.change(androidx.compose.ui.text.input.TextFieldValue(" . "))
            reject = true
            controller.schedule(null, editor.value.text, 2000, 7) { fail("unexpected success") }
            scope.coroutineContext.job.children.toList().joinAll()
            assertEquals(" . ", dao.draft(editor.key)?.body)
            assertEquals(" . ", editor.value.text)
            reject = false
            var saved = false
            controller.schedule(null, editor.value.text, 2000, 7) { saved = true }
            scope.coroutineContext.job.children.toList().joinAll()
            assertTrue(saved)
            assertEquals("", editor.value.text)
            assertNull(dao.draft(editor.key))
            assertEquals(".", dao.schedules().first().single().body)
            load.cancelAndJoin()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelUnknownDoesNotEraseTheProviderRecord() = runTest {
        dao.insert(sms)
        crash = true
        engine.sendNow(sms.id, sms.revision)
        val unknown = requireNotNull(dao.get(sms.id))
        assertEquals(ScheduleState.UNKNOWN, unknown.state)
        assertEquals(42L, unknown.providerId)
        engine.cancel(sms.id, unknown.revision)
        engine.reconcile()
        assertNull(dao.get(sms.id))
        assertFalse(providerChanges.any { it.second == ProviderResult.REMOVE })
        assertEquals(listOf(42L to ProviderResult.FAILED), providerChanges)
        assertEquals(1, sent.size)
    }

    @Test
    fun reconcileDispatchesDueRowsWithoutExactAccessButStillEnforcesGrace() = runTest {
        exact = false
        now = sms.dueAt + 1
        dao.insert(sms)
        dao.insert(sms.copy(id = "boundary", dueAt = now - 3_600_000))
        dao.insert(sms.copy(id = "expired", dueAt = now - 3_600_001))
        repeat(2) { engine.reconcile() }
        assertEquals(listOf("boundary", sms.id), sent.map { it.id })
        assertEquals(ScheduleState.OVERDUE, alerts.single().state)
        assertTrue(armed.isEmpty())
    }
}
