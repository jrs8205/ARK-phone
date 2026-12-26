package org.jarsi.arkphone.telecom

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.os.PowerManager
import android.os.Vibrator
import android.telecom.Call
import java.util.concurrent.TimeUnit
import androidx.test.core.app.ApplicationProvider
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.voip.VoipCallState
import org.jarsi.arkphone.voip.VoipForegroundService
import org.jarsi.arkphone.voip.telecom.CallControllerVoipCallUi
import org.jarsi.arkphone.voip.telecom.VoipCallActions
import org.jarsi.arkphone.voip.telecom.VoipCallDirection
import org.jarsi.arkphone.voip.telecom.VoipCallHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HardwareRingSilenceTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val power = context.getSystemService(PowerManager::class.java)
    private val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
    private val screenOff = RingingScreenOff(context)
    private lateinit var service: ArkInCallService
    private lateinit var ui: CallControllerVoipCallUi

    @Before fun setup() {
        service = Robolectric.buildService(ArkInCallService::class.java).create().get()
        service.ringSilencer = AndroidRingSilencer(service.callNotifications, service.callerAnnouncer,
            screenOff, service.carrierRingAlerts)
        ui = CallControllerVoipCallUi(context, service.callController, service.callNotifications,
            service.callerAnnouncer, service.settingsCache, service.ringSilencer, screenOff)
        shadowOf(power).setIsInteractive(true)
    }

    private fun screen(interactive: Boolean) {
        shadowOf(power).setIsInteractive(interactive)
        context.sendBroadcast(Intent(if (interactive) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun incoming() = VoipCallHandle("ark-1", "123", "Caller", VoipCallDirection.INCOMING,
        object : VoipCallActions {
            override fun answer() = Unit
            override fun reject() = Unit
            override fun hangUp() = Unit
        }, Clock { 1234L }).also { ui.added(it); ui.showIncoming(it) }

    private fun channel() = notifications.getNotification(CallNotifications.NOTIFICATION_ID)?.channelId

    @Test fun bothPowerKeyPathsAndRemoteRemovalCancelTheActualRepeatingVibration() {
        notifications.setNotificationPolicyAccessGranted(true)
        context.getSystemService(NotificationManager::class.java)
            .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        context.getSystemService(AudioManager::class.java).ringerMode = AudioManager.RINGER_MODE_VIBRATE
        val motor = shadowOf(context.getSystemService(Vibrator::class.java))
        val controller = service.callController
        val notices = service.callNotifications
        notices.ensureChannels()
        controller.onCallAdded(FakeCallHandle("carrier"))
        notices.showIncomingCall(controller.calls.value.single())
        assertTrue(motor.isVibrating)
        service.onSilenceRinger()
        assertFalse(motor.isVibrating)
        controller.onCallRemoved("carrier")
        val ark = incoming()
        assertTrue(motor.isVibrating)
        screen(false)
        assertFalse(motor.isVibrating)
        ui.removed(ark.id)
        screen(true)
        val next = incoming()
        assertTrue(motor.isVibrating)
        ui.removed(next.id)
        assertFalse(motor.isVibrating)
        assertEquals(null, channel())
    }

    @Test fun rejectFollowedByLateTelecomSilenceDoesNotExposeABlockedCaller() {
        val handle = FakeCallHandle()
        service.callController.onCallAdded(handle)
        service.carrierRingAlerts.begin(handle.id)
        service.callController.reject(handle.id)
        service.onSilenceRinger()
        assertTrue(handle.rejected)
        assertEquals(null, channel())
    }

    // Count the power-key silence watches separately from the answer-button refresh.
    private fun receivers() = shadowOf(context).getReceiversForIntent(Intent(Intent.ACTION_SCREEN_OFF))
        .filterNot { it in shadowOf(context).getReceiversForIntent(Intent(Intent.ACTION_USER_PRESENT)) }

    @Test fun telecomSilencesAllRingingCarrierHandlesOncePerRequest() {
        val silenced = mutableListOf<String>()
        service.ringSilencer = RingSilencer { silenced += it.id }
        val handles = listOf(FakeCallHandle("one"), FakeCallHandle("two"),
            FakeCallHandle("internet", viaArkCall = true),
            FakeCallHandle("active", telecomState = Call.STATE_ACTIVE),
            FakeCallHandle("held", telecomState = Call.STATE_HOLDING))
        handles.forEach(service.callController::onCallAdded)
        service.onSilenceRinger()
        assertEquals(listOf("one", "two"), silenced)
        assertEquals(1, ShadowLog.getLogsForTag("ArkPhone").count { it.msg == "Ring silence source=telecom" })
        service.callController.onCallRemoved("one")
        service.callController.onCallRemoved("two")
        service.onSilenceRinger()
        assertEquals(listOf("one", "two"), silenced)
        assertEquals(2, ShadowLog.getLogsForTag("ArkPhone").count { it.msg == "Ring silence source=telecom" })
    }

    @Test fun delayedCarrierRulesRememberSilenceWithoutPublishingABlockedCall() {
        service.callController.onCallAdded(FakeCallHandle())
        val ring = service.carrierRingAlerts.begin("call-1")
        service.onSilenceRinger()
        assertEquals(null, channel())
        assertEquals(true, ring.silenced)
        service.onSilenceRinger()
        assertEquals(null, channel())
        ring.admitted = true
        service.ringSilencer.silenceRinging(service.callController.calls.value.single())
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, channel())
        service.carrierRingAlerts.end("call-1")
        assertFalse(service.carrierRingAlerts.begin("call-1").silenced)
    }

    @Test fun ringingWhileAsleepWaitsForAnInteractiveScreenBeforeArming() {
        screen(false)
        val baseline = receivers().size
        incoming()
        assertEquals(baseline + 1, receivers().size)
        val original = channel()
        screen(false)
        assertEquals(original, channel())
        screen(true)
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertEquals(true, lock.isHeld)
        // A proximity-blanked panel can still have an interactive device.
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(original, channel())
        screen(false)
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, channel())
        assertFalse(lock.isHeld)
        assertEquals(baseline, receivers().size)
    }

    @Test fun overlappingWatchesShareOneReceiverAndLogOneScreenOff() {
        val baseline = receivers().size
        val silenced = mutableListOf<String>()
        screenOff.watch("one") { silenced += "one" }
        screenOff.watch("two") { silenced += "two" }
        assertEquals(baseline + 1, receivers().size)
        screen(false)
        assertEquals(listOf("one", "two"), silenced)
        assertEquals(baseline, receivers().size)
        assertEquals(1, ShadowLog.getLogsForTag("ArkPhone").count { it.msg == "Ring silence source=screen_off" })
    }

    @Test fun unprotectedTimeoutDoesNotSilenceAndTheNextWakeRearms() {
        incoming()
        val original = channel()
        ShadowPowerManager.getLatestWakeLock().release()
        screen(false)
        assertEquals(original, channel())
        screen(true)
        screen(false)
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, channel())
    }

    @Test fun restoredServiceWithNoLiveRequestStopsAndNeverPostsAnOngoingCall() {
        val fg = Robolectric.buildService(VoipForegroundService::class.java).create().get()
        assertEquals(android.app.Service.START_NOT_STICKY, fg.onStartCommand(null, 0, 3))
        assertTrue(shadowOf(fg).isStoppedBySelf)
        assertEquals(null, shadowOf(fg).lastForegroundNotification)
    }

    @Test fun lockedAnswerPromotesInTheSameServiceDeliveryWithNoSecondStart() {
        shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        val results = mutableListOf<Boolean>()
        lateinit var handle: VoipCallHandle
        handle = VoipCallHandle("live", "123", "Caller", VoipCallDirection.INCOMING,
            object : VoipCallActions {
                override fun answer() {
                    ui.silenceRinging(handle)
                    ui.startCallService(handle, true, results::add)
                }
                override fun reject() = Unit
                override fun hangUp() = Unit
            }, Clock { 1234L })
        ui.added(handle)
        val fg = Robolectric.buildService(VoipForegroundService::class.java).create().get()
        fg.ui = ui
        ui.startCallService(handle, false, results::add)
        val start = shadowOf(context).nextStartedService
        fg.onStartCommand(start, 0, 1)
        val ring = shadowOf(fg).lastForegroundNotification
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL, fg.foregroundServiceType)
        val answer = shadowOf(ring.actions.last().actionIntent).savedIntent
        fg.onStartCommand(answer, 0, 2)
        assertEquals(listOf(true, true), results)
        assertEquals(null, shadowOf(context).nextStartedService)
        assertTrue(fg.foregroundServiceType and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0)
        val active = shadowOf(fg).lastForegroundNotification
        assertEquals(Notification.CallStyle::class.java.name, active.extras.getString(Notification.EXTRA_TEMPLATE))
        assertEquals(CallNotifications.ACTION_HANG_UP, shadowOf(active.actions.single().actionIntent).savedIntent.action)
        ui.stopCallService()
        ui.removed(handle.id)
    }

    @Test fun answerUnregistersImmediatelyWhileMediaIsStillConnecting() {
        val baseline = receivers().size
        val call = incoming()
        assertEquals(baseline + 1, receivers().size)
        ui.silenceRinging(call)
        assertEquals(baseline, receivers().size)
        call.onState(VoipCallState.InCall)
        ui.changed()
        ui.showOngoing(call)
        screen(false)
        assertEquals(CallNotifications.CHANNEL_ONGOING, channel())
    }

    @Test fun localDeclineDropsTheScreenOffReceiver() {
        val baseline = receivers().size
        val call = incoming()
        call.onState(VoipCallState.Ended("local-reject"))
        ui.changed()
        ui.clearNotification()
        ui.removed(call.id)
        assertEquals(baseline, receivers().size)
        screen(false)
        assertEquals(null, channel())
    }

    @Test fun leavingRingingOrRemovingTheHandleDisarmsEvenAQueuedOldBroadcast() {
        val baseline = receivers()
        val call = incoming()
        val old = (receivers() - baseline.toSet()).single()
        call.onState(VoipCallState.Ended("remote-hangup"))
        ui.changed()
        assertEquals(baseline.size, receivers().size)
        ui.clearNotification()
        ui.removed(call.id)
        val next = incoming()
        val before = channel()
        shadowOf(power).setIsInteractive(false)
        old.onReceive(context, Intent(Intent.ACTION_SCREEN_OFF))
        assertEquals(before, channel())
        ui.removed(next.id)
        ui.clearNotification()
        screen(false)
        assertEquals(null, channel())
        assertEquals(baseline.size, receivers().size)
    }

    @Test fun telecomCallbackRepostsQuietlyAndLeavesTheCallAnswerable() {
        val handle = FakeCallHandle()
        service.callController.onCallAdded(handle)
        service.callNotifications.ensureChannels()
        service.callNotifications.showIncomingCall(service.callController.calls.value.single())
        service.onSilenceRinger()
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, channel())
        assertEquals(CallStatus.RINGING, service.callController.calls.value.single().status)
        assertFalse(handle.rejected)
    }

    @Test fun screenOffDuringAnInternetRingRepostsQuietly() {
        incoming()
        screen(false)
        assertEquals(CallNotifications.CHANNEL_INCOMING_SILENCED, channel())
        assertEquals(CallStatus.RINGING, service.callController.calls.value.single().status)
    }

    @Test fun swapTargetsOnlyTheRingingCallAndKeepsTheUpdateQuiet() {
        val controller = service.callController
        val other = FakeCallHandle("first", telecomState = Call.STATE_ACTIVE)
        val handle = FakeCallHandle("second")
        controller.onCallAdded(other)
        controller.onCallAdded(handle)
        val notices = service.callNotifications
        notices.ensureChannels()
        notices.showIncomingCall(controller.calls.value.last())
        fun current() = notifications.getNotification(CallNotifications.NOTIFICATION_ID)
        assertEquals(true, current().actions.last().actionIntent.isActivity)
        screen(false)
        val locked = current()
        assertFalse(locked.actions.last().actionIntent.isActivity)
        assertEquals(null, locked.fullScreenIntent)
        assertEquals(true, locked.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
        val answer = shadowOf(locked.actions.last().actionIntent).savedIntent
        screen(true)
        assertEquals(true, current().actions.last().actionIntent.isActivity)
        val receiver = CallActionReceiver().apply { callController = controller }
        receiver.onReceive(context, answer)
        assertEquals(true, handle.answered)
        assertFalse(other.answered)
        handle.answered = false
        handle.telecomState = Call.STATE_ACTIVE
        controller.onCallChanged()
        notices.showOngoingCall(controller.calls.value.last())
        receiver.onReceive(context, answer)
        assertFalse(handle.answered)
        val hangUp = shadowOf(current().actions.single().actionIntent).savedIntent
        receiver.onReceive(context, hangUp)
        assertEquals(true, handle.disconnected)
        assertFalse(other.disconnected)
        notices.clear()
    }

    @Test fun oldButtonsCannotAnswerDeclineOrEndARepeatCallAndArkHangUpIgnoresTheCarrier() {
        val controller = service.callController
        val notices = service.callNotifications
        val carrier = FakeCallHandle("carrier", telecomState = Call.STATE_ACTIVE)
        val old = FakeCallHandle("old", viaArkCall = true)
        val next = FakeCallHandle("next", viaArkCall = true)
        val receiver = CallActionReceiver().apply { callController = controller }
        controller.onCallAdded(carrier)
        controller.onCallAdded(old)
        val info = controller.calls.value.last()
        val stale = notices.buildIncomingCall(info, direct = true).actions.toList() +
            notices.buildOngoingCall(info.copy(status = CallStatus.ACTIVE)).actions.single()
        controller.onCallRemoved(old.id)
        controller.onCallAdded(next)
        stale.forEach { receiver.onReceive(context, shadowOf(it.actionIntent).savedIntent) }
        assertFalse(next.answered || next.rejected || next.disconnected)
        next.telecomState = Call.STATE_ACTIVE
        controller.onCallChanged()
        val stop = notices.buildOngoingCall(controller.calls.value.last()).actions.single()
        receiver.onReceive(context, shadowOf(stop.actionIntent).savedIntent)
        assertEquals(true, next.disconnected)
        assertFalse(carrier.disconnected)
    }

    @Test fun endingAWaitingRingRestoresTheOtherCallsHangUpAndDisarmsSwaps() {
        val notices = service.callNotifications
        notices.ensureChannels()
        val active = CallInfo("first", "123", null, CallStatus.ACTIVE, 1)
        val waiting = active.copy(id = "waiting", status = CallStatus.RINGING)
        notices.showOngoingCall(active)
        notices.showIncomingCall(waiting)
        notices.callEnded(waiting.id, listOf(active))
        screen(false)
        val current = notifications.getNotification(CallNotifications.NOTIFICATION_ID)
        assertEquals(CallNotifications.CHANNEL_ONGOING, current.channelId)
        assertEquals(active.id, shadowOf(current.actions.single().actionIntent)
            .savedIntent.getStringExtra(CallNotifications.EXTRA_CALL_ID))
        notices.clear()
    }

    @Test fun userPresentBeforeKeyguardClearsStillRestoresActivityAnswerQuietly() {
        val notices = service.callNotifications
        notices.ensureChannels()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val main = shadowOf(Looper.getMainLooper())
        shadowOf(context).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        fun current() = notifications.getNotification(CallNotifications.NOTIFICATION_ID)
        for (ark in listOf(false, true)) {
            notices.callScreenVisible(true)
            val info = CallInfo("ring-$ark", "123", null, CallStatus.RINGING, null, viaArkCall = ark)
            keyguard.setKeyguardLocked(ark)
            notices.showIncomingCall(info)
            if (!ark) {
                assertTrue(current().actions.last().actionIntent.isActivity)
                screen(false)
                keyguard.setKeyguardLocked(true)
                screen(true)
            }
            main.idleFor(3, TimeUnit.SECONDS) // PIN entry outlasts the wake-up rechecks.
            assertFalse(current().actions.last().actionIntent.isActivity)
            context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            main.idleFor(250, TimeUnit.MILLISECONDS)
            assertFalse(current().actions.last().actionIntent.isActivity)
            keyguard.setKeyguardLocked(false)
            main.idleFor(1, TimeUnit.SECONDS)
            val updated = current()
            val answer = updated.actions.last().actionIntent
            assertTrue(answer.isActivity)
            assertEquals(info.id, shadowOf(answer).savedIntent.getStringExtra(CallNotifications.EXTRA_CALL_ID))
            assertTrue(updated.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(0, updated.flags and Notification.FLAG_INSISTENT)
            assertEquals(null, updated.fullScreenIntent)
            notices.clear()
        }
    }

    @Test fun aDelayedUnlockCheckCannotRepostAnEndedRingOverTheOngoingCall() {
        val notices = service.callNotifications
        notices.ensureChannels()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val main = shadowOf(Looper.getMainLooper())
        keyguard.setKeyguardLocked(true)
        val info = CallInfo("old", "123", null, CallStatus.RINGING, null)
        notices.silenceRinging(info)
        context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        main.idle()
        notices.showOngoingCall(info.copy(status = CallStatus.ACTIVE))
        keyguard.setKeyguardLocked(false)
        main.idleFor(3, TimeUnit.SECONDS)
        assertEquals(CallNotifications.CHANNEL_ONGOING, channel())
        notices.clear()
    }

    @Test fun ringWatcherAcceptsUnlockFromSystemUiAndOnlyListensForProtectedActions() {
        val notices = service.callNotifications
        notices.ensureChannels()
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        notices.showIncomingCall(CallInfo("ring", "123", null, CallStatus.RINGING, null))

        // A broadcast sent by this app would also reach a non-exported receiver.
        val watcher = shadowOf(context).registeredReceivers.single {
            it.intentFilter.hasAction(Intent.ACTION_USER_PRESENT)
        }
        assertEquals(Context.RECEIVER_EXPORTED, watcher.flags)
        assertEquals(
            setOf(Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT),
            watcher.intentFilter.actionsIterator().asSequence().toSet(),
        )
        notices.clear()
        assertTrue(shadowOf(context).getReceiversForIntent(Intent(Intent.ACTION_USER_PRESENT)).isEmpty())
    }
}
