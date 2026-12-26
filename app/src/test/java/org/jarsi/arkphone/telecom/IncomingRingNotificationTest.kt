package org.jarsi.arkphone.telecom

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jarsi.arkphone.testing.FakeVoipCallGateway
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class IncomingRingNotificationTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
    private val output = RecordingRingOutput()
    private val notices = CallNotifications(context, IncomingRingPlayer(output)) {
        java.util.Optional.of(FakeVoipCallGateway())
    }
    private val call = CallInfo("one", "123", "Caller", CallStatus.RINGING, null)
    private fun current() = shadowOf(manager).getNotification(CallNotifications.NOTIFICATION_ID)

    @Before fun setup() {
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
        audio.setStreamVolume(AudioManager.STREAM_RING, 5, 0)
        notices.ensureChannels()
    }

    @Test fun ringingAfterMessagesAndMissedCallsHasOnlyOneIndependentSourceOfBothEffects() {
        for (id in listOf(10018, 10018, 2)) {
            manager.notify(id, Notification.Builder(context, "other")
                .setSmallIcon(android.R.drawable.sym_call_missed)
                .setCategory(if (id == 2) Notification.CATEGORY_MISSED_CALL else Notification.CATEGORY_MESSAGE)
                .build())
        }
        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0)
        notices.showIncomingCall(call)
        output.complete(0)
        assertEquals(listOf("vibrate", "start 0"), output.events)
        assertDisplay(NotificationManager.IMPORTANCE_DEFAULT, false)
        assertEquals(2, current().actions.size)
        notices.silenceRinging(call)
        assertEquals(setOf("cancel", "release 0"), output.events.takeLast(2).toSet())
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, current().channelId)
        notices.clear()
    }

    @Test fun lockedArkRingHasAHigherSilentChannelAndKeepsItsPathThroughUnlock() {
        shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        keyguard.setKeyguardLocked(true)
        notices.showIncomingCall(call.copy(viaArkCall = true))
        val before = current().channelId
        assertDisplay(NotificationManager.IMPORTANCE_HIGH, true)
        assertFalse(current().actions.last().actionIntent.isActivity)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        keyguard.setKeyguardLocked(false)
        context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(current().actions.last().actionIntent.isActivity)
        assertEquals(before, current().channelId)
        assertNull(current().fullScreenIntent)
        assertTrue(current().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        output.complete(0)
        assertEquals(listOf("vibrate", "start 0"), output.events)
        notices.callEnded(call.id, emptyList())
        assertTrue("release 0" in output.events)
    }

    @Test fun foregroundArkDoesNotBannerAndBackgroundVoiceOnlyStillCan() {
        notices.showIncomingCall(call.copy(viaArkCall = true))
        assertDisplay(NotificationManager.IMPORTANCE_DEFAULT, false)
        notices.clear()
        notices.showIncomingCall(call.copy(id = "two", viaArkCall = true), silentRing = true, arkBanner = true)
        assertDisplay(NotificationManager.IMPORTANCE_HIGH, true)
        assertEquals(1, output.ready.size)
        assertEquals(listOf("vibrate", "cancel", "vibrate"), output.events)
        notices.clear()
    }

    private fun assertDisplay(importance: Int, fullScreen: Boolean) {
        val n = current()
        val channel = manager.getNotificationChannel(n.channelId)
        assertEquals(importance, channel.importance)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertEquals(0, n.flags and Notification.FLAG_INSISTENT)
        assertEquals(Notification.GROUP_ALERT_ALL, n.groupAlertBehavior)
        assertEquals(fullScreen, n.fullScreenIntent != null)
        assertEquals(Notification.CATEGORY_CALL, n.category)
    }

    @Test fun dndRetainsPersonInsistenceAndBothOldChannels() {
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        for (ark in listOf(false, true)) {
            val info = call.copy(viaArkCall = ark)
            notices.showIncomingCall(info, arkBanner = ark)
            val n = current()
            assertEquals(if (ark) CallNotifications.CHANNEL_INCOMING_ARK else CallNotifications.CHANNEL_INCOMING,
                n.channelId)
            assertTrue(n.flags and Notification.FLAG_INSISTENT != 0)
            assertEquals("tel:123", n.extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST,
                android.app.Person::class.java)!!.single().uri)
            notices.clear()
            notices.showIncomingCall(info, silentRing = true, arkBanner = ark)
            val voice = manager.getNotificationChannel(current().channelId)
            assertNull(voice.sound)
            assertTrue(voice.shouldVibrate())
            notices.clear()
        }
        assertTrue(output.events.isEmpty())
        assertTrue(output.ready.isEmpty())
    }

    @Test fun waitingUsesThePlatformsInCallCueAndNeverOurFullRing() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        notices.showIncomingCall(call)
        assertEquals(CallNotifications.CHANNEL_INCOMING, current().channelId)
        assertTrue(output.events.isEmpty())
        assertTrue(output.ready.isEmpty())
        notices.clear()
    }

    @Test fun whileCallAudioIsStillConnectingAWaitingCallCannotLoopOrVibrate() {
        notices.showIncomingCall(call, waiting = true)
        assertDisplay(NotificationManager.IMPORTANCE_DEFAULT, false)
        assertTrue(output.events.isEmpty())
        assertTrue(output.ready.isEmpty())
        notices.clear()
    }

    @Test fun manuallyAddedChannelEffectsCannotDoubleTheRing() {
        val channel = manager.getNotificationChannel(CallNotifications.CHANNEL_DISPLAY)
        manager.deleteNotificationChannel(channel.id)
        channel.enableVibration(true)
        manager.createNotificationChannel(channel)
        assertTrue(manager.getNotificationChannel(channel.id).shouldVibrate())
        notices.showIncomingCall(call)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, current().groupAlertBehavior)
        assertEquals(listOf("vibrate"), output.events)
        notices.clear()
    }

    @Test fun replacementAndLateRemovalDoNotInterfereWithTheNewCall() {
        notices.showIncomingCall(call)
        notices.showIncomingCall(call.copy(id = "two"))
        notices.stopRinging("one")
        notices.silenceRinging(call)
        notices.callEnded("one", emptyList())
        assertDisplay(NotificationManager.IMPORTANCE_DEFAULT, false)
        output.complete(0)
        output.complete(1)
        assertFalse("start 0" in output.events)
        assertTrue("start 1" in output.events)
        assertFalse("release 1" in output.events)
        notices.showOngoingCall(call.copy(id = "two", status = CallStatus.ACTIVE))
        assertTrue("release 1" in output.events)
        assertEquals(2, output.events.count { it == "cancel" })
    }

    @Test @Config(sdk = [29])
    fun olderPhonesUseTheSamePlayerAndRespectVibrateWhenRinging() {
        Settings.System.putInt(context.contentResolver, Settings.System.VIBRATE_WHEN_RINGING, 0)
        notices.showIncomingCall(call)
        output.complete(0)
        assertEquals(listOf("start 0"), output.events)
        notices.clear()
        Settings.System.putInt(context.contentResolver, Settings.System.VIBRATE_WHEN_RINGING, 1)
        notices.showIncomingCall(call)
        assertEquals("vibrate", output.events.last())
        notices.clear()
    }
}
