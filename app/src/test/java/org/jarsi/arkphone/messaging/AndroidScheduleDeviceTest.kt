package org.jarsi.arkphone.messaging

import android.Manifest
import android.app.*
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.ScheduleState
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.jarsi.arkphone.testing.FakeSimRepository
import org.jarsi.arkphone.testing.FakeSmsRole
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidScheduleDeviceTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val role = FakeSmsRole(true)
    private val perms = FakePermissionChecker()
    private val sims = FakeSimRepository(listOf(SimCard(7, 0, null, null, null, null, false)))
    private val device = AndroidScheduleDevice(app, perms, role, sims)
    private val row = ScheduledSms("key", "0401234567", ".", System.currentTimeMillis() + 60_000, 7, "here", 1)

    @Test
    fun specialAccessIsCheckedOnEachArm() {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse(device.exactAllowed())
        assertTrue(runCatching { device.arm(row, row.dueAt) }.isFailure)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        device.arm(row, row.dueAt)
        assertEquals(row.dueAt, alarms.scheduledAlarms.single().triggerAtMs)
    }

    @Test
    fun simRoleAndPermissionMustAllBePresent() = runTest {
        assertFalse(device.canSend(7))
        perms.grant(Manifest.permission.SEND_SMS)
        assertTrue(device.canSend(7))
        assertFalse(device.canSend(4))
        role.held = false
        assertFalse(device.canSend(7))
    }

    @Test
    fun unknownHasExplicitResendAndCancelWhileOverdueHasSendAndEdit() {
        val alerts = shadowOf(app.getSystemService(NotificationManager::class.java))
        device.notifyUser(row.copy(state = ScheduleState.UNKNOWN))
        val first = alerts.allNotifications.single()
        assertEquals(listOf("Send again", "Cancel"), first.actions.map { it.title.toString() })
        assertEquals(ScheduleReceiver.SEND, shadowOf(first.actions[0].actionIntent).savedIntent.action)
        assertEquals(ScheduleReceiver.CANCEL, shadowOf(first.actions[1].actionIntent).savedIntent.action)
        device.dismiss(row)
        assertTrue(alerts.allNotifications.isEmpty())
        device.notifyUser(row.copy(state = ScheduleState.OVERDUE))
        assertEquals(listOf("Send now", "Edit"), alerts.allNotifications.single().actions.map { it.title.toString() })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LegacyScheduleDeviceTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val device = AndroidScheduleDevice(app, FakePermissionChecker(), FakeSmsRole(true), FakeSimRepository())
    private val row = ScheduledSms("key", "0401234567", ".", System.currentTimeMillis() + 60_000, 7, "here", 1)

    @Test
    fun legacyExactWakeUsesDistinctPendingIntentsAndCancellationMatchesOnlyOneRevision() {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        assertTrue(device.exactAllowed())
        device.arm(row, row.dueAt)
        val edit = row.copy(revision = 2)
        device.arm(edit, row.dueAt + 1)
        device.disarm(row)
        val remaining = alarms.scheduledAlarms.single()
        assertTrue(remaining.isAllowWhileIdle)
        assertEquals(AlarmManager.RTC_WAKEUP, remaining.type)
        assertEquals(row.dueAt + 1, remaining.triggerAtMs)
        assertEquals("2", shadowOf(remaining.operation).savedIntent.data?.lastPathSegment)
    }
}
