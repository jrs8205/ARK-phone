package org.jarsi.arkphone.telecom

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Locale
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.AnnounceMode
import org.jarsi.arkphone.testing.FakeVoipCallGateway
import org.jarsi.arkphone.ui.incall.InCallActivity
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

    private fun assertOrdinaryCarrierPost(notification: Notification = current()) {
        assertNotEquals(Notification.CallStyle::class.java.name, notification.extras.getString(Notification.EXTRA_TEMPLATE))
        assertNull(notification.fullScreenIntent)
    }

    @Before fun setup() {
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
        audio.setStreamVolume(AudioManager.STREAM_RING, 5, 0)
        notices.ensureChannels()
    }

    @Test
    @Config(sdk = [26, 29, 30, 31, 35, 36])
    fun incomingTextFollowsTheCallThroughBannerSystemAndQuietUpdates() {
        for (ark in listOf(false, true)) {
            val info = call.copy(viaArkCall = ark)
            val display = if (ark) CallNotifications.CHANNEL_DISPLAY_ARK else CallNotifications.CHANNEL_DISPLAY_CARRIER
            val system = if (ark) CallNotifications.CHANNEL_INCOMING_ARK else CallNotifications.CHANNEL_INCOMING
            val expected = if (ark) "Incoming ARK call" else "Incoming call"
            for (notice in listOf(
                notices.buildIncomingCall(info, channel = display),
                notices.buildIncomingCall(info, channel = system),
                notices.buildIncomingCall(info, channel = CallNotifications.CHANNEL_DISPLAY, update = true),
                notices.buildIncomingCall(info, channel = system, update = true),
                notices.buildIncomingCall(info, channel = CallNotifications.CHANNEL_INCOMING_SILENCED, quiet = true),
            )) {
                assertEquals(notice.channelId, expected, notice.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
                assertEquals("Caller", notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            }
        }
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
        assertOrdinaryCarrierPost()
        assertDisplay(NotificationManager.IMPORTANCE_DEFAULT, false)
        assertEquals(2, current().actions.size)
        notices.silenceRinging(call)
        assertEquals(setOf("cancel", "release 0"), output.events.takeLast(2).toSet())
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, current().channelId)
        assertOrdinaryCarrierPost()
        notices.clear()
    }

    @Test fun carrierBannerUsesCallStyleWithTheOriginalActionsAndReturnsToAnOrdinaryRow() {
        notices.callScreenVisible(true)
        notices.showIncomingCall(call.copy(displayName = " "))
        output.complete(0)
        assertOrdinaryCarrierPost()
        val original = current().actions.map { it.actionIntent }

        notices.callScreenVisible(false)
        val banner = current()
        assertEquals(CallNotifications.CHANNEL_DISPLAY_CARRIER, banner.channelId)
        assertDisplay(NotificationManager.IMPORTANCE_HIGH, true)
        assertEquals(Notification.CallStyle::class.java.name, banner.extras.getString(Notification.EXTRA_TEMPLATE))
        assertEquals(Notification.VISIBILITY_PUBLIC, banner.visibility)
        assertEquals(banner.contentIntent, banner.fullScreenIntent)
        assertEquals(original, banner.actions.map { it.actionIntent })
        val (decline, answer) = banner.actions.map { it.actionIntent }
        assertTrue(decline.isBroadcast)
        assertTrue(answer.isActivity)
        val intents = listOf(decline, answer).map { shadowOf(it).savedIntent }
        assertEquals(listOf(CallNotifications.ACTION_DECLINE, CallNotifications.ACTION_ANSWER), intents.map { it.action })
        assertEquals(listOf(CallActionReceiver::class.java.name, InCallActivity::class.java.name),
            intents.map { it.component!!.className })
        assertTrue(intents.all { it.getStringExtra(CallNotifications.EXTRA_CALL_ID) == call.id })
        val person = banner.extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST,
            android.app.Person::class.java)!!.single()
        assertEquals(call.number, person.name.toString())
        assertEquals("tel:123", person.uri)

        notices.callScreenVisible(true)
        assertOrdinaryCarrierPost()
        assertEquals(CallNotifications.CHANNEL_DISPLAY, current().channelId)
        assertTrue(current().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(original, current().actions.map { it.actionIntent })
        assertEquals(1, shadowOf(manager).size())
        assertEquals(listOf("vibrate", "start 0"), output.events)
        notices.showOngoingCall(call.copy(status = CallStatus.ACTIVE))
        assertEquals(CallNotifications.CHANNEL_ONGOING, current().channelId)
        assertOrdinaryCarrierPost()
        notices.clear()
    }

    @Test fun carrierChannelAloneCannotSelectCallStyleWhenTheFullScreenIntentIsOmitted() {
        val channel = CallNotifications.CHANNEL_DISPLAY_CARRIER
        assertOrdinaryCarrierPost(notices.buildIncomingCall(call, channel = channel, quiet = true))
        assertOrdinaryCarrierPost(notices.buildIncomingCall(call, channel = channel, update = true))
        notices.callScreenVisible(true)
        assertOrdinaryCarrierPost(notices.buildIncomingCall(call, channel = channel))
    }

    @Test fun lockedArkAnswerTargetsTheServiceAndTelecomCanRecogniseTheCall() {
        shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        keyguard.setKeyguardLocked(true)
        notices.showIncomingCall(call.copy(viaArkCall = true))
        val answer = current().actions.last().actionIntent
        assertTrue(answer.isService)
        assertEquals(org.jarsi.arkphone.voip.VoipForegroundService::class.java.name,
            shadowOf(answer).savedIntent.component!!.className)
        assertEquals(Notification.CallStyle::class.java.name, current().extras.getString(Notification.EXTRA_TEMPLATE))
        notices.clear()
    }

    @Test fun hiddenCallsRegainOneSilentBannerOnUnlock() {
        shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        for (ark in listOf(false, true)) {
            keyguard.setKeyguardLocked(true)
            notices.showIncomingCall(call.copy(viaArkCall = ark))
            keyguard.setKeyguardLocked(false)
            context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()
            assertDisplay(NotificationManager.IMPORTANCE_HIGH, true)
            assertEquals(Notification.CallStyle::class.java.name, current().extras.getString(Notification.EXTRA_TEMPLATE))
            assertTrue(current().actions.last().actionIntent.isActivity)
            assertEquals(0, current().flags and Notification.FLAG_ONLY_ALERT_ONCE)
            assertEquals(2, current().actions.size)
            notices.clear()
        }
        assertEquals(2, output.ready.size)
    }

    @Test fun lockedArkRingHasAHigherSilentChannelAndKeepsItsPathThroughUnlock() {
        shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        keyguard.setKeyguardLocked(true)
        notices.showIncomingCall(call.copy(viaArkCall = true))
        assertDisplay(NotificationManager.IMPORTANCE_HIGH, true)
        notices.callScreenVisible(true)
        val before = current().channelId
        assertDisplay(NotificationManager.IMPORTANCE_DEFAULT, false)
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

    @Test fun homeAndReturnDoNotRestartTheRingOrReviveASilencedBanner() {
        for (ark in listOf(false, true)) {
            val info = call.copy(viaArkCall = ark)
            notices.callScreenVisible(true)
            notices.showIncomingCall(info)
            notices.callScreenVisible(false)
            assertDisplay(NotificationManager.IMPORTANCE_HIGH, true)
            notices.callScreenVisible(true)
            assertDisplay(NotificationManager.IMPORTANCE_DEFAULT, false)
            assertTrue(current().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            notices.silenceRinging(info)
            notices.callScreenVisible(false)
            shadowOf(Looper.getMainLooper()).idleFor(3, java.util.concurrent.TimeUnit.SECONDS)
            assertNull(current().fullScreenIntent)
            assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, current().channelId)
            notices.clear()
        }
        assertEquals(2, output.ready.size)
    }

    @Test fun rapidUnlockRechecksOnceAndOnlyForTheSameHiddenRing() {
        shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        keyguard.setKeyguardLocked(true)
        notices.showIncomingCall(call.copy(viaArkCall = true))
        val main = shadowOf(Looper.getMainLooper())
        keyguard.setKeyguardLocked(false)
        context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        main.idle()
        val initial = current()
        assertNotNull(initial.fullScreenIntent)
        main.idleFor(2200, java.util.concurrent.TimeUnit.MILLISECONDS)
        val retry = current()
        assertNotSame(initial, retry)
        assertNotNull(retry.fullScreenIntent)
        main.idleFor(5, java.util.concurrent.TimeUnit.SECONDS)
        assertSame(retry, current())
        assertEquals(1, output.ready.size)
        notices.clear()
    }

    @Test fun dndAndCallWaitingNeverGetASecondAlertOnUnlock() {
        for (dnd in listOf(false, true)) {
            if (dnd) manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            else audio.mode = AudioManager.MODE_IN_COMMUNICATION
            keyguard.setKeyguardLocked(true)
            notices.showIncomingCall(call)
            assertOrdinaryCarrierPost()
            val channel = current().channelId
            keyguard.setKeyguardLocked(false)
            context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(channel, current().channelId)
            assertOrdinaryCarrierPost()
            assertTrue(current().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertTrue(output.events.isEmpty())
            notices.clear()
            audio.mode = AudioManager.MODE_NORMAL
        }
    }

    @Test fun foregroundArkDoesNotBannerAndBackgroundVoiceOnlyStillCan() {
        notices.showIncomingCall(call.copy(viaArkCall = true))
        assertDisplay(NotificationManager.IMPORTANCE_DEFAULT, false)
        notices.clear()
        notices.showIncomingCall(call.copy(id = "two", viaArkCall = true), announceMode = AnnounceMode.VOICE_ONLY, arkBanner = true)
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

    private val filters = listOf(
        NotificationManager.INTERRUPTION_FILTER_ALL,
        NotificationManager.INTERRUPTION_FILTER_PRIORITY,
        NotificationManager.INTERRUPTION_FILTER_NONE,
        NotificationManager.INTERRUPTION_FILTER_ALARMS,
        NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
    )

    @Test fun everyFilterAndAnnouncementUsesOneRingPathForCarrierAndLockedArk() {
        keyguard.setKeyguardLocked(true)
        for (filter in filters) for (mode in AnnounceMode.entries) for (ark in listOf(false, true)) {
            val case = "filter=$filter mode=$mode ark=$ark"
            manager.setInterruptionFilter(filter)
            val info = call.copy(viaArkCall = ark)
            val system = filter != NotificationManager.INTERRUPTION_FILTER_ALL
            val tone = !system && mode != AnnounceMode.VOICE_ONLY
            val prepared = output.ready.size
            val before = output.events.size
            val plan = requireNotNull(notices.showIncomingCall(info, announceMode = mode))
            assertEquals(case, if (system) RingPath.SYSTEM else RingPath.APP, plan.path)
            assertEquals(case, mode, plan.announceMode)
            assertEquals(case, !system && mode != AnnounceMode.OFF, plan.willSpeak)
            assertEquals(case, !system && mode == AnnounceMode.VOICE_ONLY, plan.silentRing)
            val n = current()
            val channel = manager.getNotificationChannel(n.channelId)
            val expected = when {
                system && ark -> CallNotifications.CHANNEL_INCOMING_ARK
                system -> CallNotifications.CHANNEL_INCOMING
                ark -> CallNotifications.CHANNEL_DISPLAY_ARK
                else -> CallNotifications.CHANNEL_DISPLAY
            }
            assertEquals(case, expected, n.channelId)
            assertEquals(case, if (ark) "Incoming ARK call" else "Incoming call",
                n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertEquals(case, system, channel.sound != null)
            assertEquals(case, system, channel.shouldVibrate())
            assertEquals(case, system, n.flags and Notification.FLAG_INSISTENT != 0)
            assertEquals(case, if (ark) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT,
                channel.importance)
            assertEquals(case, ark, n.fullScreenIntent != null)
            assertEquals(case, Notification.CATEGORY_CALL, n.category)
            assertEquals(case, "tel:123", n.extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST,
                android.app.Person::class.java)!!.single().uri)
            assertEquals(case, if (tone) 1 else 0, output.ready.size - prepared)
            if (tone) output.complete(prepared)
            val effects = buildList {
                if (!system) add("vibrate")
                if (tone) add("start $prepared")
            }
            assertEquals(case, effects, output.events.drop(before))
            notices.silenceRinging(info)
            val quiet = current()
            assertEquals(case, CallNotifications.CHANNEL_INCOMING_SILENCED, quiet.channelId)
            assertNull(case, quiet.fullScreenIntent)
            assertEquals(case, 0, quiet.flags and Notification.FLAG_INSISTENT)
            assertTrue(case, quiet.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(case, n.actions.map { it.actionIntent }, quiet.actions.map { it.actionIntent })
            notices.clear()
        }
    }

    @Test fun newArkChannelsDoNotAskToBypassDnd() {
        for (id in listOf(CallNotifications.CHANNEL_INCOMING_ARK, CallNotifications.CHANNEL_INCOMING_ARK_SILENT)) {
            val channel = manager.getNotificationChannel(id)
            assertFalse(id, channel.canBypassDnd())
            assertEquals(id, NotificationManager.IMPORTANCE_HIGH, channel.importance)
            assertTrue(id, channel.shouldVibrate())
            if (id == CallNotifications.CHANNEL_INCOMING_ARK) {
                assertEquals(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), channel.sound)
                assertEquals(AudioAttributes.USAGE_NOTIFICATION_RINGTONE, channel.audioAttributes.usage)
            } else {
                assertNull(channel.sound)
            }
        }
    }

    @Test fun localeChangeRenamesBothArkChannelsAndKeepsUserChoices() {
        val channels = mapOf(
            CallNotifications.CHANNEL_INCOMING_ARK to R.string.notification_channel_incoming_ark,
            CallNotifications.CHANNEL_INCOMING_ARK_SILENT to R.string.notification_channel_incoming_ark_silent,
        )
        fun localized(language: String) = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) },
        )
        val english = localized("en")
        val finnish = localized("fi")
        val customSound = Uri.parse("content://media/internal/audio/media/123")
        fun checkChoices(id: String) {
            val channel = manager.getNotificationChannel(id)
            assertEquals(id, customSound, channel.sound)
            assertFalse(id, channel.shouldVibrate())
            assertEquals(id, NotificationManager.IMPORTANCE_LOW, channel.importance)
            assertTrue(id, channel.canBypassDnd())
        }
        for ((id, name) in channels) {
            val channel = manager.getNotificationChannel(id)
            manager.deleteNotificationChannel(id)
            channel.name = english.getString(name)
            channel.setSound(customSound, channel.audioAttributes)
            channel.enableVibration(false)
            channel.importance = NotificationManager.IMPORTANCE_LOW
            channel.setBypassDnd(true)
            manager.createNotificationChannel(channel)
            checkChoices(id)
            assertNotEquals(finnish.getString(name), manager.getNotificationChannel(id).name.toString())
        }
        CallNotifications(finnish, IncomingRingPlayer(output)) {
            java.util.Optional.of(FakeVoipCallGateway())
        }.ensureChannels()
        for ((id, name) in channels) {
            assertEquals(id, finnish.getString(name), manager.getNotificationChannel(id).name.toString())
            checkChoices(id)
        }
    }

    @Test fun existingArkChannelChoicesSurviveSetupAndDnd() {
        val id = CallNotifications.CHANNEL_INCOMING_ARK
        val channel = manager.getNotificationChannel(id)
        manager.deleteNotificationChannel(id)
        channel.setBypassDnd(true)
        channel.setSound(null, null)
        channel.enableVibration(false)
        manager.createNotificationChannel(channel)
        notices.ensureChannels()
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        notices.showIncomingCall(call.copy(viaArkCall = true), arkBanner = true)
        val actual = manager.getNotificationChannel(current().channelId)
        assertEquals(id, actual.id)
        assertTrue(actual.canBypassDnd())
        assertNull(actual.sound)
        assertFalse(actual.shouldVibrate())
        assertTrue(output.ready.isEmpty())
        assertTrue(output.events.isEmpty())
        notices.clear()
    }

    @Test fun waitingBeforeCallAudioIsReadyCannotStartAFullRingtoneEvenInDnd() {
        for (filter in filters) for (ark in listOf(false, true)) {
            manager.setInterruptionFilter(filter)
            val plan = notices.showIncomingCall(call.copy(viaArkCall = ark), waiting = true, arkBanner = ark)
            assertEquals(RingPath.WAITING, plan?.path)
            assertDisplay(if (ark) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT, ark)
            notices.clear()
        }
        assertTrue(output.events.isEmpty())
        assertTrue(output.ready.isEmpty())
    }

    @Test fun waitingUsesThePlatformsInCallCueAndNeverOurFullRing() {
        for (audioMode in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            audio.mode = audioMode
            for (filter in filters) for (mode in AnnounceMode.entries) for (ark in listOf(false, true)) {
                manager.setInterruptionFilter(filter)
                val plan = notices.showIncomingCall(call.copy(viaArkCall = ark), announceMode = mode,
                    waiting = true, arkBanner = ark)
                assertEquals(RingPath.IN_CALL, plan?.path)
                val silent = filter == NotificationManager.INTERRUPTION_FILTER_ALL && mode == AnnounceMode.VOICE_ONLY
                val channel = when {
                    ark && silent -> CallNotifications.CHANNEL_INCOMING_ARK_SILENT
                    ark -> CallNotifications.CHANNEL_INCOMING_ARK
                    silent -> CallNotifications.CHANNEL_INCOMING_SILENT
                    else -> CallNotifications.CHANNEL_INCOMING
                }
                assertEquals(channel, current().channelId)
                notices.clear()
            }
        }
        assertTrue(output.events.isEmpty())
        assertTrue(output.ready.isEmpty())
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
