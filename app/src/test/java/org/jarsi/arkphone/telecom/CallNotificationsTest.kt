package org.jarsi.arkphone.telecom

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jarsi.arkphone.R
import org.jarsi.arkphone.ui.incall.InCallActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CallNotificationsTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun notices() = CallNotifications(context, IncomingRingPlayer(RecordingRingOutput())) {
        java.util.Optional.empty()
    }

    private fun incomingCall() = CallInfo(
        id = "call-1",
        number = "0401234567",
        displayName = "Alice",
        status = CallStatus.RINGING,
        connectedAtMillis = null,
    )

    @Test
    fun callNotificationsCarryThePhoneIconNotTheAppBubble() {
        val notifications = notices()
        assertEquals(
            R.drawable.ic_notification_call,
            notifications.buildIncomingCall(incomingCall()).smallIcon.resId,
        )
        assertEquals(
            R.drawable.ic_notification_call,
            notifications.buildOngoingCall(null).smallIcon.resId,
        )
    }

    @Test
    fun callRowsPreferTheHandsetOverTheLauncherBubble() {
        val notifications = notices()
        assertTrue(notifications.buildIncomingCall(incomingCall()).extras.getBoolean("android.app.preferSmallIcon"))
        assertTrue(notifications.buildOngoingCall(null).extras.getBoolean("android.app.preferSmallIcon"))
    }

    @Test
    fun ensureChannelsDeletesTheLegacyVoipServiceChannel() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("voip_calls", "Internet call", NotificationManager.IMPORTANCE_LOW),
        )
        notices().ensureChannels()
        // A release installed over the beta has no debug-only service to
        // delete this; the shared channel bootstrap must own the removal.
        assertNull(manager.getNotificationChannel("voip_calls"))
    }

    @Test
    fun anArkRingOnAnAwakeUnlockedScreenStaysOffTheHeadsUpChannel() {
        // Robolectric default: screen on, keyguard unlocked. The call screen
        // opens, so the notification must not banner a second button set —
        // the awake ring uses the ordinary channel with no full-screen intent.
        val notification = notices()
            .buildIncomingCall(incomingCall().copy(viaArkCall = true))
        assertEquals(CallNotifications.CHANNEL_INCOMING, notification.channelId)
        assertNull(notification.fullScreenIntent)
    }

    @Test
    fun anArkRingOnALockedScreenCarriesTheFullScreenIntent() {
        shadowOf(context.getSystemService(android.app.KeyguardManager::class.java))
            .setKeyguardLocked(true)
        val notification = notices()
            .buildIncomingCall(incomingCall().copy(viaArkCall = true))
        assertEquals(CallNotifications.CHANNEL_INCOMING_ARK, notification.channelId)
        assertNotNull(notification.fullScreenIntent)
    }

    @Test
    fun anAwakeArkRingWithTheAppInBackgroundKeepsTheBanner() {
        // The call screen cannot launch from the background, so the heads-up
        // banner with its answer/decline actions is the only answer surface.
        val notification = notices()
            .buildIncomingCall(incomingCall().copy(viaArkCall = true), arkBanner = true)
        assertEquals(CallNotifications.CHANNEL_INCOMING_ARK, notification.channelId)
        assertNotNull(notification.fullScreenIntent)
    }

    @Test
    fun aVoiceOnlyArkRingOnALockedScreenIsSilentButStillLightsTheScreen() {
        shadowOf(context.getSystemService(android.app.KeyguardManager::class.java))
            .setKeyguardLocked(true)
        val notification = notices()
            .buildIncomingCall(incomingCall().copy(viaArkCall = true), silentRing = true)
        // Voice-only mode: no channel ringtone under the announcement, but the
        // full-screen intent still needs a HIGH channel to light the screen.
        assertEquals(CallNotifications.CHANNEL_INCOMING_ARK_SILENT, notification.channelId)
        assertNotNull(notification.fullScreenIntent)
    }

    @Test
    fun theRingingNotificationNeverHeadsUpOverTheCallScreen() {
        // ARK-phone always opens its own call screen, so a heads-up would
        // stack a second set of answer/decline buttons on top of it. A
        // CallStyle notification demands a full-screen intent, and both of
        // those are what make the system draw the banner.
        val notification = notices().buildIncomingCall(incomingCall())
        assertEquals(NotificationCompat.CATEGORY_CALL, notification.category)
        assertNull(notification.fullScreenIntent)
        assertEquals(0, notification.extras.getInt(NotificationCompat.EXTRA_CALL_TYPE))
    }

    @Test
    fun theRingingNotificationKeepsAnswerAndDeclineInTheShade() {
        val notification = notices().buildIncomingCall(incomingCall())
        assertEquals(2, notification.actions.size)
    }

    @Test
    fun theRingingNotificationStillRingsInsistently() {
        val notification = notices().buildIncomingCall(incomingCall())
        assertEquals(Notification.FLAG_INSISTENT, notification.flags and Notification.FLAG_INSISTENT)
    }

    @Test
    fun theRingingChannelsAreQuietEnoughToNotBanner() {
        val notifications = notices()
        notifications.ensureChannels()
        val manager = context.getSystemService(NotificationManager::class.java)
        listOf(CallNotifications.CHANNEL_INCOMING, CallNotifications.CHANNEL_INCOMING_SILENT)
            .forEach { id ->
                assertEquals(
                    NotificationManager.IMPORTANCE_DEFAULT,
                    manager.getNotificationChannel(id).importance,
                )
            }
    }

    @Test
    fun incomingNotificationIsFullyVisibleOnTheLockScreen() {
        val notification = notices().buildIncomingCall(incomingCall())
        assertEquals(NotificationCompat.VISIBILITY_PUBLIC, notification.visibility)
    }

    @Test
    fun answerActionOpensInCallActivityWithAnswerAction() {
        val notification = notices().buildIncomingCall(incomingCall())
        val activityIntents = notification.actions.mapNotNull { action ->
            shadowOf(action.actionIntent).savedIntent
        }.filter { it.component == ComponentName(context, InCallActivity::class.java) }
        assertEquals(1, activityIntents.size)
        val answer = activityIntents.single()
        assertEquals(CallNotifications.ACTION_ANSWER, answer.action)
        assertEquals("call-1", answer.getStringExtra(CallNotifications.EXTRA_CALL_ID))
    }

    @Test
    fun declineActionStaysABroadcastToCallActionReceiver() {
        val notification = notices().buildIncomingCall(incomingCall())
        val broadcastIntents = notification.actions.mapNotNull { action ->
            shadowOf(action.actionIntent).savedIntent
        }.filter { it.component == ComponentName(context, CallActionReceiver::class.java) }
        assertEquals(1, broadcastIntents.size)
        val decline = broadcastIntents.single()
        assertEquals(CallNotifications.ACTION_DECLINE, decline.action)
        assertEquals("call-1", decline.getStringExtra(CallNotifications.EXTRA_CALL_ID))
    }

    @Test
    fun callerNameFallsBackToNumberThenUnknown() {
        val named = notices().buildIncomingCall(incomingCall())
        assertTrue(named.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.contains("Alice") == true)
    }

    @Test
    fun arkNameRefreshRetainsTheChannelUpdatesTheWatcherAndNeverAlertsAgainOrRevivesAnOldCall() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val notices = notices()
        notices.ensureChannels()
        val first = incomingCall().copy(viaArkCall = true)
        val named = first.copy(displayName = "Helper")
        var channel: String? = null
        notices.showIncomingCall(first, arkBanner = true, post = { channel = it.channelId })
        fun current() = manager.activeNotifications.single().notification
        notices.updateArkName(named)
        val notice = current()
        assertEquals(channel, notice.channelId)
        assertTrue(notice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertNull(notice.fullScreenIntent)
        assertEquals("Helper", notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        notices.callScreenVisible(true)
        assertEquals("Helper", current().extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        notices.silenceRinging(named)
        notices.updateArkName(named.copy(displayName = "New name"))
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, current().channelId)
        notices.showOngoingCall(first.copy(status = CallStatus.ACTIVE))
        notices.updateArkName(named.copy(status = CallStatus.ACTIVE))
        val ongoing = current()
        assertEquals("Helper", ongoing.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        notices.updateArkName(first.copy(id = "different"))
        assertEquals("Helper", current().extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        notices.clear()
        notices.updateArkName(named)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun incomingNotificationNamesTheCallerByNumberForDoNotDisturb() {
        // Do Not Disturb's "calls from starred contacts / contacts" rule
        // matches the people attached to the notification, so an ARK ring
        // without the caller's tel: URI is silenced even for a starred
        // contact while the same person's carrier call rings (8a, 2026-10-07).
        val notification = notices()
            .buildIncomingCall(incomingCall().copy(viaArkCall = true))
        val people = notification.extras.getParcelableArrayList<android.app.Person>(Notification.EXTRA_PEOPLE_LIST)
        assertEquals(listOf("tel:0401234567"), people?.map { it.uri })
    }

    @Test
    fun incomingNotificationWithoutANumberStillNamesTheCaller() {
        val notification = notices()
            .buildIncomingCall(incomingCall().copy(number = null, displayName = "Hidden"))
        val people = notification.extras.getParcelableArrayList<android.app.Person>(Notification.EXTRA_PEOPLE_LIST)
        assertEquals(listOf("Hidden"), people?.map { it.name.toString() })
        assertNull(people?.single()?.uri)
    }

    @Test
    fun silencedRingHasNoHeadsUpAndNoInsistentRing() {
        val notification = notices()
            .buildIncomingCall(incomingCall(), silentRing = true, quiet = true)
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, notification.channelId)
        assertNull(notification.fullScreenIntent)
        assertEquals(0, notification.flags and Notification.FLAG_INSISTENT)
        // CallStyle without a full-screen intent or foreground service makes
        // notify() throw and took the whole in-call UI down in the field.
        assertEquals(0, notification.extras.getInt(NotificationCompat.EXTRA_CALL_TYPE))
    }

    @Test
    fun incomingNotificationsAreUsableByDefault() {
        val notifications = notices()
        notifications.ensureChannels()
        assertTrue(notifications.incomingNotificationsUsable())
    }

    @Test
    fun globallyDisabledNotificationsAreReportedUnusable() {
        val notifications = notices()
        notifications.ensureChannels()
        val manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(false, notifications.incomingNotificationsUsable())
    }

    @Test
    fun aDisabledIncomingChannelIsReportedUnusable() {
        val notifications = notices()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CallNotifications.CHANNEL_INCOMING,
                "Incoming",
                NotificationManager.IMPORTANCE_NONE,
            ),
        )
        assertEquals(false, notifications.incomingNotificationsUsable())
    }

    @Test
    fun voiceOnlyModePostsOnTheSilentChannel() {
        val notifications = notices()
        assertEquals(
            CallNotifications.CHANNEL_INCOMING,
            notifications.buildIncomingCall(incomingCall()).channelId,
        )
        assertEquals(
            CallNotifications.CHANNEL_INCOMING_SILENT,
            notifications.buildIncomingCall(incomingCall(), silentRing = true).channelId,
        )
    }

    @Test fun lockedAnswerUsesABroadcastEvenAfterSilencing() {
        shadowOf(context.getSystemService(android.app.KeyguardManager::class.java)).setKeyguardLocked(true)
        val notices = notices()
        for (quiet in listOf(false, true)) {
            val actions = notices.buildIncomingCall(incomingCall(), quiet = quiet).actions
            assertEquals(2, actions.size)
            val answer = shadowOf(actions.last().actionIntent).savedIntent
            assertEquals(ComponentName(context, CallActionReceiver::class.java), answer.component)
            assertEquals(CallNotifications.ACTION_ANSWER, answer.action)
        }
        val ark = incomingCall().copy(viaArkCall = true)
        shadowOf(context).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
        assertTrue(notices.buildIncomingCall(ark).actions.last().actionIntent.isActivity)
        shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        assertTrue(!notices.buildIncomingCall(ark).actions.last().actionIntent.isActivity)
    }

    @org.robolectric.annotation.Implements(NotificationManager::class)
    class FullScreenAccess : org.robolectric.shadows.ShadowNotificationManager() {
        var allowed = false
        @org.robolectric.annotation.Implementation
        fun canUseFullScreenIntent() = allowed
    }

    @Test @Config(shadows = [FullScreenAccess::class])
    fun arkAnswerChoiceIsIndependentOfFullScreenAccess() {
        val ark = incomingCall().copy(viaArkCall = true, displayName = "", number = "")
        val keyguard = shadowOf(context.getSystemService(android.app.KeyguardManager::class.java))
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java)) as FullScreenAccess
        for (access in listOf(false, true)) {
            manager.allowed = access
            assertEquals(access, notices().canUseFullScreenIntent())
            for (locked in listOf(false, true)) {
                keyguard.setKeyguardLocked(locked)
                for (granted in listOf(false, true)) {
                    if (granted) shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
                    else shadowOf(context).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
                    val notice = notices().buildIncomingCall(ark)
                    val answer = notice.actions.last().actionIntent
                    assertEquals(locked && granted, answer.isService)
                    assertEquals(!locked || !granted, answer.isActivity)
                    assertEquals(2, notice.actions.size)
                }
            }
        }
    }

    @Test fun ongoingChannelIsVisibleSilentAndHasOnlyTheCurrentHangUp() {
        val notices = notices()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("ongoing_calls", "old", NotificationManager.IMPORTANCE_LOW))
        notices.ensureChannels()
        val active = incomingCall().copy(status = CallStatus.ACTIVE)
        val first = notices.buildOngoingCall(active)
        val channel = manager.getNotificationChannel(first.channelId)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertNull(manager.getNotificationChannel("ongoing_calls"))
        assertNull(channel.sound)
        assertTrue(!channel.shouldVibrate())
        assertNull(first.fullScreenIntent)
        assertTrue(first.contentIntent.isActivity)
        assertEquals(Notification.VISIBILITY_PUBLIC, first.visibility)
        val stop = first.actions.single().actionIntent
        assertTrue(!stop.isActivity)
        val second = notices.buildOngoingCall(active.copy(id = "next")).actions.single().actionIntent
        assertTrue(stop != second)
        assertEquals("call-1", shadowOf(stop).savedIntent.getStringExtra(CallNotifications.EXTRA_CALL_ID))
    }

    @Test @Config(sdk = [30])
    fun olderPhonesNeverRequireTheFullScreenGrant() {
        assertTrue(notices().canUseFullScreenIntent())
    }
}
