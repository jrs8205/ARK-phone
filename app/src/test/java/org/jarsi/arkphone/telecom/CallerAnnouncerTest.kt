package org.jarsi.arkphone.telecom

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.os.PowerManager
import org.robolectric.Shadows.shadowOf
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.model.AnnounceMode
import org.jarsi.arkphone.data.model.ContactMatch
import org.jarsi.arkphone.data.model.Settings
import org.jarsi.arkphone.testing.FakeContactsRepository
import org.jarsi.arkphone.testing.FakeSettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CallerAnnouncerTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private class FakeSpeechEngine : SpeechEngine {
        val spoken = mutableListOf<String>()
        var stops = 0
        override fun speak(text: String) { spoken += text }
        override fun stop() { stops++ }
    }

    private fun ringingCall(name: String? = "Alice", number: String? = "0401234567") =
        CallInfo("call-1", number, name, CallStatus.RINGING, null)

    private fun ring(
        mode: AnnounceMode = AnnounceMode.WITH_RINGTONE,
        filter: Int = NotificationManager.INTERRUPTION_FILTER_ALL,
    ) = incomingRingPlan(filter, false, AudioManager.RINGER_MODE_NORMAL, 5, true, mode)

    private fun TestScope.announcer(
        speech: FakeSpeechEngine,
        mode: AnnounceMode = AnnounceMode.WITH_RINGTONE,
        intervalSeconds: Int = 4,
        gate: Boolean = true,
        contacts: FakeContactsRepository = FakeContactsRepository(),
        announceWhatsApp: Boolean = false,
    ) = CallerAnnouncer(
        context,
        FakeSettingsRepository(
            Settings(
                announceMode = mode,
                announceIntervalSeconds = intervalSeconds,
                announceWhatsApp = announceWhatsApp,
            ),
        ),
        contacts,
        speech,
        { gate },
        CoroutineScope(StandardTestDispatcher(testScheduler)),
        RingingScreenOff(context),
    )

    @Test
    fun withRingtoneSpeaksExactlyTwice() = runTest {
        val speech = FakeSpeechEngine()
        announcer(speech).onRinging(ringingCall(), ring(), 4)
        runCurrent()
        assertEquals(listOf("Alice is calling"), speech.spoken)
        advanceTimeBy(CallerAnnouncer.REPEAT_DELAY_MILLIS)
        runCurrent()
        assertEquals(2, speech.spoken.size)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, speech.spoken.size)
    }

    @Test
    fun voiceOnlyRepeatsAtTheConfiguredInterval() = runTest {
        val speech = FakeSpeechEngine()
        // The repository and live gate now disagree with the posted ring.
        val announcer = announcer(speech, mode = AnnounceMode.OFF, gate = false)
        announcer.onRinging(ringingCall(), ring(AnnounceMode.VOICE_ONLY), 5)
        runCurrent()
        assertEquals(1, speech.spoken.size)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, speech.spoken.size)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(4, speech.spoken.size)
        // The repeat loop never completes on its own; without this, runTest's
        // final advanceUntilIdle spins the virtual clock forever.
        announcer.onRingingStopped("call-1")
    }

    @Test
    fun voiceOnlyStopsWhenRingingStops() = runTest {
        val speech = FakeSpeechEngine()
        val announcer = announcer(speech)
        announcer.onRinging(ringingCall(), ring(AnnounceMode.VOICE_ONLY), 4)
        runCurrent()
        announcer.onRingingStopped("call-1")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, speech.spoken.size)
        assertEquals(1, speech.stops)
    }

    @Test
    fun offSpeaksNothing() = runTest {
        val speech = FakeSpeechEngine()
        announcer(speech).onRinging(ringingCall(), ring(AnnounceMode.OFF), 4)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, speech.spoken.size)
    }

    @Test
    fun aRestrictedRingSpeaksNothing() = runTest {
        val speech = FakeSpeechEngine()
        announcer(speech).onRinging(ringingCall(), ring(filter = NotificationManager.INTERRUPTION_FILTER_NONE), 4)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, speech.spoken.size)
    }

    @Test
    fun aRefusedRingCannotGainSpeechWhileDispatchIsPending() = runTest {
        val speech = FakeSpeechEngine()
        val manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        val announcer = CallerAnnouncer(context,
            FakeSettingsRepository(Settings(announceMode = AnnounceMode.VOICE_ONLY)),
            FakeContactsRepository(), speech, AndroidAnnounceGate(context), backgroundScope, RingingScreenOff(context))
        context.getSystemService(AudioManager::class.java).ringerMode = AudioManager.RINGER_MODE_NORMAL
        val notices = CallNotifications(context, IncomingRingPlayer(RecordingRingOutput())) {
            java.util.Optional.empty()
        }
        notices.ensureChannels()
        val info = ringingCall()
        val plan = notices.showIncomingCall(info, announceMode = AnnounceMode.VOICE_ONLY) { notification ->
            assertEquals(CallNotifications.CHANNEL_INCOMING, notification.channelId)
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        }
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, manager.currentInterruptionFilter)
        announcer.onRinging(info, requireNotNull(plan), 4)
        runCurrent()
        announcer.onRingingStopped(info.id)
        notices.clear()
        assertEquals(emptyList<String>(), speech.spoken)
    }

    @Test
    fun unknownCallerIsAnnouncedAsUnknown() = runTest {
        val speech = FakeSpeechEngine()
        announcer(speech).onRinging(ringingCall(name = null, number = null), ring(), 4)
        runCurrent()
        assertEquals(listOf("Unknown caller is calling"), speech.spoken)
    }

    @Test
    fun screenOffStopsWhatsAppSpeechAndARefreshCannotRestartIt() = runTest {
        val power = context.getSystemService(PowerManager::class.java)
        shadowOf(power).setIsInteractive(true)
        val speech = FakeSpeechEngine()
        val announcer = announcer(speech, announceWhatsApp = true)
        announcer.onWhatsAppRinging("wa", "Alice")
        runCurrent()
        assertEquals(1, speech.spoken.size)
        shadowOf(power).setIsInteractive(false)
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertEquals(1, speech.stops)
        announcer.onWhatsAppRinging("wa", "Alice")
        advanceTimeBy(12_000)
        runCurrent()
        assertEquals(1, speech.spoken.size)
        announcer.onWhatsAppRingingStopped("wa")
        assertEquals(1, speech.stops)
        announcer.onWhatsAppRinging("wa", "Bob")
        runCurrent()
        assertEquals("Bob is calling on WhatsApp", speech.spoken.last())
        announcer.onWhatsAppRingingStopped("wa")
    }

    @Test
    fun whatsAppRepeatsAtTheSliderIntervalUntilStopped() = runTest {
        val speech = FakeSpeechEngine()
        val announcer = announcer(speech, mode = AnnounceMode.OFF, intervalSeconds = 6, announceWhatsApp = true)
        announcer.onWhatsAppRinging("wa-key-1", "Jarsi")
        runCurrent()
        assertEquals(listOf("Jarsi is calling on WhatsApp"), speech.spoken)
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(2, speech.spoken.size)
        announcer.onWhatsAppRingingStopped("wa-key-1")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, speech.spoken.size)
        assertEquals(1, speech.stops)
    }

    @Test
    fun silencingWhatsAppDoesNotInterruptANewerCarrierUtterance() = runTest {
        val speech = FakeSpeechEngine()
        val announcer = announcer(speech, announceWhatsApp = true)
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        announcer.onWhatsAppRinging("wa", "Alice")
        runCurrent()
        announcer.onRinging(ringingCall("Bob"), ring(), 4)
        runCurrent()
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertEquals(0, speech.stops)
        announcer.onWhatsAppRingingStopped("wa")
        announcer.onRingingStopped("call-1")
        assertEquals(1, speech.stops)
    }

    @Test
    fun losingTheListenerReleasesTheWhatsAppReceiverAndStopsRepeats() = runTest {
        val baseline = shadowOf(context).getReceiversForIntent(Intent(Intent.ACTION_SCREEN_OFF)).size
        val speech = FakeSpeechEngine()
        val announcer = announcer(speech, announceWhatsApp = true)
        announcer.onWhatsAppRinging("wa", "Alice")
        runCurrent()
        assertEquals(baseline + 1, shadowOf(context).getReceiversForIntent(Intent(Intent.ACTION_SCREEN_OFF)).size)
        announcer.onWhatsAppListenerDisconnected()
        runCurrent()
        assertEquals(baseline, shadowOf(context).getReceiversForIntent(Intent(Intent.ACTION_SCREEN_OFF)).size)
        advanceTimeBy(12_000)
        assertEquals(1, speech.spoken.size)
    }

    @Test
    fun whatsAppAnnouncementStopsAtTheSafetyWindow() = runTest {
        val speech = FakeSpeechEngine()
        val announcer = announcer(speech, mode = AnnounceMode.OFF, intervalSeconds = 10, announceWhatsApp = true)
        announcer.onWhatsAppRinging("wa-key-1", "Jarsi")
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals(0, shadowOf(context).getReceiversForIntent(Intent(Intent.ACTION_SCREEN_OFF)).size)
        assertEquals(1, speech.stops)
        val spokenAfterWindow = speech.spoken.size
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals(spokenAfterWindow, speech.spoken.size)
        announcer.onWhatsAppRingingStopped("wa-key-1")
    }

    @Test
    fun whatsAppToggleOffSpeaksNothing() = runTest {
        val speech = FakeSpeechEngine()
        announcer(speech, announceWhatsApp = false)
            .onWhatsAppRinging("wa-key-1", "Jarsi")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, speech.spoken.size)
    }

    @Test
    fun unknownWhatsAppCallerGetsTheUnknownText() = runTest {
        val speech = FakeSpeechEngine()
        val announcer = announcer(speech, announceWhatsApp = true)
        announcer.onWhatsAppRinging("wa-key-1", null)
        runCurrent()
        assertEquals(listOf("Unknown caller is calling on WhatsApp"), speech.spoken)
        announcer.onWhatsAppRingingStopped("wa-key-1")
    }

    private val savedNumber = "+358 40 1960771"

    private fun assertUnverifiedWhatsAppNumber(notification: Notification) = runTest {
        val caller = whatsAppCaller(notification)
        assertEquals(WhatsAppCall(null, savedNumber), caller)
        val speech = FakeSpeechEngine()
        val contacts = FakeContactsRepository().apply {
            matchesByNumber[savedNumber] = ContactMatch("Bob", null)
        }
        val announcer = announcer(speech, contacts = contacts, announceWhatsApp = true)
        announcer.onWhatsAppRinging("wa", caller.callerName, caller.callerNumber)
        runCurrent()
        announcer.onWhatsAppRingingStopped("wa")
        assertEquals(listOf("$savedNumber is calling on WhatsApp"), speech.spoken)
        assertEquals(0, contacts.lookupCalls)
    }

    @Test
    fun numericWhatsAppPersonCannotImpersonateASavedContact() {
        val notification = Notification.Builder(context, "test").setContentTitle("Other").build()
        notification.extras.putParcelable("android.callPerson", Person.Builder().setName(savedNumber).build())
        assertUnverifiedWhatsAppNumber(notification)
    }

    @Test
    fun numericWhatsAppTitleIsSpokenWithoutContactLookup() {
        assertUnverifiedWhatsAppNumber(
            Notification.Builder(context, "test").setContentTitle("\u2066$savedNumber\u2069").build(),
        )
    }

    @Test
    fun whatsAppNumberAfterFromIsSpokenWithoutContactLookup() {
        assertUnverifiedWhatsAppNumber(
            Notification.Builder(context, "test").setContentTitle("[ 0401234567 ]")
                .setContentText("Incoming voice call from $savedNumber").build(),
        )
    }

    @Test
    fun whatsAppFreeTextNumberIsSpokenWithoutContactLookup() {
        assertUnverifiedWhatsAppNumber(
            Notification.Builder(context, "test").setContentText("Call: $savedNumber").build(),
        )
    }

    @Test
    fun whatsAppPersonNameIsSpokenAsShown() = runTest {
        val notification = Notification.Builder(context, "test").setContentTitle(savedNumber).build()
        notification.extras.putParcelable("android.callPerson", Person.Builder().setName("Alice Smith").build())
        val caller = whatsAppCaller(notification)
        val speech = FakeSpeechEngine()
        val contacts = FakeContactsRepository()
        val announcer = announcer(speech, contacts = contacts, announceWhatsApp = true)
        announcer.onWhatsAppRinging("wa", caller.callerName, caller.callerNumber)
        runCurrent()
        announcer.onWhatsAppRingingStopped("wa")
        assertEquals(listOf("Alice Smith is calling on WhatsApp"), speech.spoken)
        assertEquals(0, contacts.lookupCalls)
    }

    @Test
    fun unmatchedWhatsAppCallerNumberIsSpokenAsTheNumber() = runTest {
        val speech = FakeSpeechEngine()
        val announcer = announcer(speech, announceWhatsApp = true)
        announcer.onWhatsAppRinging("wa-key-1", null, "+358 44 5552841")
        runCurrent()
        assertEquals(listOf("+358 44 5552841 is calling on WhatsApp"), speech.spoken)
        announcer.onWhatsAppRingingStopped("wa-key-1")
    }

    @Test
    fun missingDisplayNameIsResolvedFromContacts() = runTest {
        val speech = FakeSpeechEngine()
        val contacts = FakeContactsRepository().apply {
            matchesByNumber["0401234567"] = ContactMatch("Bob", null)
        }
        announcer(speech, contacts = contacts).onRinging(ringingCall(name = null), ring(), 4)
        runCurrent()
        assertEquals(listOf("Bob is calling"), speech.spoken)
    }
}
