package org.jarsi.arkphone.telecom

import android.app.Application
import android.app.Notification
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import org.jarsi.arkphone.data.model.CallType
import org.jarsi.arkphone.data.model.Contact
import org.jarsi.arkphone.testing.FakeContactsRepository
import org.jarsi.arkphone.testing.FakeWhatsAppCallLogRepository
import org.jarsi.arkphone.util.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class WhatsAppCallMonitorTest {

    private fun TestScope.monitor(
        repository: FakeWhatsAppCallLogRepository,
        contacts: FakeContactsRepository = FakeContactsRepository(),
    ) = WhatsAppCallMonitor(
        repository,
        contacts,
        Clock { testScheduler.currentTime },
        CoroutineScope(StandardTestDispatcher(testScheduler)),
    )

    private fun caller(
        name: String? = "Matti Meikäläinen",
        number: String? = null,
        video: Boolean = false,
    ) = WhatsAppCall(name, number, video)

    @Test
    fun aStorageFailureWhileRecordingIsLoggedNotThrown() = runTest {
        // A table write is refused while a backup restore is left pending
        // on a failing disk; the monitor runs on the application scope,
        // where an uncaught exception would take the process down at the
        // end of every WhatsApp call.
        val repository = FakeWhatsAppCallLogRepository().apply { failWith = IOException("storage unavailable") }
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted("key-1", WhatsAppCallNotificationKind.ONGOING, caller(), established = true)
        advanceTimeBy(10_000)
        monitor.onCallNotificationRemoved("key-1")
        advanceUntilIdle()
        assertTrue(repository.recorded.isEmpty())
    }

    @Test
    fun aNumberInTheTitleIsRecordedAsANumberWithoutAName() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notification = Notification.Builder(context, "test")
            .setContentTitle("+358 40 1960771").build()
        monitor.onCallNotificationPosted("call", WhatsAppCallNotificationKind.RINGING, whatsAppCaller(notification))
        monitor.onCallNotificationRemoved("call")
        advanceTimeBy(WhatsAppCallMonitor.ANSWER_GRACE_MILLIS)
        runCurrent()
        val record = repository.recorded.single()
        assertEquals(null, record.callerName)
        assertEquals("+358 40 1960771", record.callerNumber)
    }

    @Test
    fun unansweredRingingRecordsAMissedCall() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted("ring-1", WhatsAppCallNotificationKind.RINGING, caller())
        advanceTimeBy(8_000)
        monitor.onCallNotificationRemoved("ring-1")
        advanceTimeBy(WhatsAppCallMonitor.ANSWER_GRACE_MILLIS + 1)
        runCurrent()
        val record = repository.recorded.single()
        assertEquals(CallType.MISSED, record.type)
        assertEquals("Matti Meikäläinen", record.callerName)
        assertEquals(0L, record.timestampMillis)
        assertEquals(0L, record.durationSeconds)
    }

    @Test
    fun answeredCallRecordsIncomingWithDuration() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted("ring-1", WhatsAppCallNotificationKind.RINGING, caller())
        advanceTimeBy(4_000)
        monitor.onCallNotificationRemoved("ring-1")
        advanceTimeBy(1_000)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller(name = null))
        advanceTimeBy(65_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        val record = repository.recorded.single()
        assertEquals(CallType.INCOMING, record.type)
        assertEquals(65L, record.durationSeconds)
        assertEquals(0L, record.timestampMillis)
    }

    @Test
    fun ongoingBeforeRingingRemovalStillCountsAsAnswered() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted("ring-1", WhatsAppCallNotificationKind.RINGING, caller())
        advanceTimeBy(4_000)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller(name = null))
        advanceTimeBy(500)
        monitor.onCallNotificationRemoved("ring-1")
        advanceTimeBy(30_000)
        monitor.onCallNotificationRemoved("call-1")
        advanceTimeBy(WhatsAppCallMonitor.ANSWER_GRACE_MILLIS + 1)
        runCurrent()
        val record = repository.recorded.single()
        assertEquals(CallType.INCOMING, record.type)
        assertEquals("Matti Meikäläinen", record.callerName)
    }

    @Test
    fun ongoingAloneRecordsAnOutgoingCall() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted(
            "call-1", WhatsAppCallNotificationKind.ONGOING, caller(), established = true,
        )
        advanceTimeBy(30_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        val record = repository.recorded.single()
        assertEquals(CallType.OUTGOING, record.type)
        assertEquals(30L, record.durationSeconds)
        assertEquals(0L, record.timestampMillis)
    }

    @Test
    fun ongoingUpdateDoesNotRestartTheCall() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted(
            "call-1", WhatsAppCallNotificationKind.ONGOING, caller(), established = true,
        )
        advanceTimeBy(10_000)
        monitor.onCallNotificationPosted(
            "call-1", WhatsAppCallNotificationKind.ONGOING, caller(), established = true,
        )
        advanceTimeBy(10_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        assertEquals(20L, repository.recorded.single().durationSeconds)
    }

    @Test
    fun ringingUpdateDuringAnOngoingCallDoesNotResurrectTheRinging() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        // WhatsApp drives the whole call through ONE notification key:
        // ringing -> connecting -> a stray ringing update -> in-call.
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.RINGING, caller())
        advanceTimeBy(4_000)
        monitor.onCallNotificationPosted(
            "call-1", WhatsAppCallNotificationKind.ONGOING, caller(name = null),
        )
        advanceTimeBy(300)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.RINGING, caller())
        advanceTimeBy(100)
        monitor.onCallNotificationPosted(
            "call-1", WhatsAppCallNotificationKind.ONGOING, caller(name = null), established = true,
        )
        advanceTimeBy(20_000)
        monitor.onCallNotificationRemoved("call-1")
        advanceTimeBy(WhatsAppCallMonitor.ANSWER_GRACE_MILLIS + 1)
        runCurrent()
        val record = repository.recorded.single()
        assertEquals(CallType.INCOMING, record.type)
        assertEquals(20L, record.durationSeconds)
        assertEquals("Matti Meikäläinen", record.callerName)
    }

    @Test
    fun postedReportsTheEffectiveKindForAnnouncementDecisions() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        assertEquals(
            WhatsAppCallNotificationKind.RINGING,
            monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.RINGING, caller()),
        )
        assertEquals(
            WhatsAppCallNotificationKind.ONGOING,
            monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller()),
        )
        assertEquals(
            WhatsAppCallNotificationKind.ONGOING,
            monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.RINGING, caller()),
        )
    }

    @Test
    fun outgoingThatWasNeverEstablishedRecordsZeroDuration() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller())
        advanceTimeBy(30_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        val record = repository.recorded.single()
        assertEquals(CallType.OUTGOING, record.type)
        assertEquals(0L, record.durationSeconds)
    }

    @Test
    fun establishedUpdateStartsTheDurationClock() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller())
        advanceTimeBy(10_000)
        monitor.onCallNotificationPosted(
            "call-1", WhatsAppCallNotificationKind.ONGOING, caller(), established = true,
        )
        advanceTimeBy(30_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        assertEquals(30L, repository.recorded.single().durationSeconds)
    }

    @Test
    fun ringingCallerIsPreferredForAnsweredCalls() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted(
            "ring-1",
            WhatsAppCallNotificationKind.RINGING,
            caller(name = null, number = "+358 44 5552841"),
        )
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller(name = null))
        advanceTimeBy(10_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        assertEquals("+358 44 5552841", repository.recorded.single().callerNumber)
    }

    @Test
    fun staleRingingDoesNotTurnAnOngoingIntoIncoming() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted("ring-1", WhatsAppCallNotificationKind.RINGING, caller())
        advanceTimeBy(WhatsAppCallMonitor.STALE_RINGING_MILLIS + 1)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller(name = "Muu"))
        advanceTimeBy(10_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        val record = repository.recorded.single()
        assertEquals(CallType.OUTGOING, record.type)
        assertEquals("Muu", record.callerName)
    }

    @Test
    fun nameOnlyCallerGetsItsNumberFromContacts() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val contacts = FakeContactsRepository().apply {
            allContacts.value = listOf(
                Contact(1, "Matti Meikäläinen", "+358 44 5552841", null, false),
            )
        }
        val monitor = monitor(repository, contacts)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller())
        advanceTimeBy(10_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        val record = repository.recorded.single()
        assertEquals("Matti Meikäläinen", record.callerName)
        assertEquals("+358 44 5552841", record.callerNumber)
    }

    @Test
    fun anAmbiguousContactNameResolvesNoNumber() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val contacts = FakeContactsRepository().apply {
            allContacts.value = listOf(
                Contact(1, "Matti Meikäläinen", "+358 44 5552841", null, false),
                Contact(2, "Matti Meikäläinen", "+358 40 1112223", null, false),
            )
        }
        val monitor = monitor(repository, contacts)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller())
        advanceTimeBy(10_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        val record = repository.recorded.single()
        assertEquals("Matti Meikäläinen", record.callerName)
        assertEquals(null, record.callerNumber)
    }

    @Test
    fun theSourcePackageIsRecorded() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted(
            "call-1",
            WhatsAppCallNotificationKind.ONGOING,
            caller().copy(sourcePackage = "com.whatsapp.w4b"),
        )
        advanceTimeBy(10_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        assertEquals("com.whatsapp.w4b", repository.recorded.single().sourcePackage)
    }

    @Test
    fun videoFlagIsRecorded() = runTest {
        val repository = FakeWhatsAppCallLogRepository()
        val monitor = monitor(repository)
        monitor.onCallNotificationPosted("call-1", WhatsAppCallNotificationKind.ONGOING, caller(video = true))
        advanceTimeBy(10_000)
        monitor.onCallNotificationRemoved("call-1")
        runCurrent()
        assertEquals(true, repository.recorded.single().isVideo)
    }
}
