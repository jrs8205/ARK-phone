package org.jarsi.arkphone.telecom

import android.app.NotificationManager
import android.media.AudioManager
import org.jarsi.arkphone.data.model.AnnounceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class RecordingRingOutput : RingOutput {
    val ready = mutableListOf<(RingTone) -> Unit>()
    val events = mutableListOf<String>()
    var audible = true

    override fun vibrate() { events += "vibrate" }
    override fun stopVibrating() { events += "cancel" }
    override fun canPlay() = audible
    override fun prepare(onReady: (RingTone) -> Unit) { ready += onReady }

    fun complete(index: Int, fail: Boolean = false) {
        ready[index](object : RingTone {
            override fun play() {
                events += "start $index"
                check(!fail)
            }

            override fun release() { events += "release $index" }
        })
    }
}

class IncomingRingPlayerTest {
    private val output = RecordingRingOutput()
    private val player = IncomingRingPlayer(output)

    private fun plan(
        mode: Int = AudioManager.RINGER_MODE_NORMAL,
        volume: Int = 5,
        vibrateForCalls: Boolean = true,
        announceMode: AnnounceMode = AnnounceMode.OFF,
        filter: Int = NotificationManager.INTERRUPTION_FILTER_ALL,
        inCall: Boolean = false,
    ) = incomingRingPlan(filter, inCall, mode, volume, vibrateForCalls, announceMode)

    @Test fun ownRingFollowsModeVolumeVibrationAndVoiceOnly() {
        assertEquals(RingPlan(RingPath.APP, true, true), plan())
        assertEquals(RingPlan(RingPath.APP, true, false), plan(vibrateForCalls = false))
        assertEquals(RingPlan(RingPath.APP, false, true), plan(volume = 0))
        val voice = plan(announceMode = AnnounceMode.VOICE_ONLY)
        assertTrue(voice.willSpeak && voice.vibrate)
        assertFalse(voice.sound)
        assertEquals(RingPlan(RingPath.APP, false, true),
            plan(AudioManager.RINGER_MODE_VIBRATE, vibrateForCalls = false))
        assertEquals(RingPlan(RingPath.APP, false, false), plan(AudioManager.RINGER_MODE_SILENT))
        val voiceWithoutVibration = plan(announceMode = AnnounceMode.VOICE_ONLY, vibrateForCalls = false)
        assertTrue(voiceWithoutVibration.willSpeak)
        assertFalse(voiceWithoutVibration.sound || voiceWithoutVibration.vibrate)
    }

    @Test fun everyRestrictedOrUnknownFilterAndCallWaitingLeaveThePlayerIdle() {
        val system = RingPlan(RingPath.SYSTEM, false, false)
        for (filter in listOf(NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_ALARMS, NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN)) {
            assertEquals(system, plan(filter = filter))
            assertEquals(system.copy(announceMode = AnnounceMode.VOICE_ONLY),
                plan(filter = filter, announceMode = AnnounceMode.VOICE_ONLY))
        }
        assertEquals(system.copy(path = RingPath.IN_CALL), plan(inCall = true))
        player.start("waiting", system)
        assertTrue(output.events.isEmpty())
        assertTrue(output.ready.isEmpty())
    }

    @Test fun silentAndVibrateModesNeverPromiseSpeechOrSelectTheVoiceOnlyChannel() {
        for (mode in listOf(AudioManager.RINGER_MODE_SILENT, AudioManager.RINGER_MODE_VIBRATE)) {
            for (announce in AnnounceMode.entries) for (inCall in listOf(false, true)) {
                val ring = plan(mode, announceMode = announce, inCall = inCall)
                assertFalse(ring.willSpeak)
                assertFalse(ring.silentRing)
                assertFalse(ring.sound)
                assertEquals(!inCall && mode == AudioManager.RINGER_MODE_VIBRATE, ring.vibrate)
            }
        }
    }

    @Test fun aBlockedOrNotYetAdmittedCarrierCanOnlyRememberSilence() {
        val alerts = CarrierRingAlerts()
        val interval = alerts.begin("a")
        assertTrue(alerts.deferSilence("a"))
        assertTrue(interval.silenced)
        assertFalse(interval.admitted)
        alerts.retire("a")
        assertEquals(null, alerts.current("a"))
        assertTrue(alerts.deferSilence("a"))
        alerts.end("a")
        assertEquals(null, alerts.current("a"))
        assertFalse(alerts.begin("a").silenced)
    }

    @Test fun silenceBeforePreparationCompletesReleasesWithoutEverPlaying() {
        player.start("a", plan())
        player.stop("a")
        player.stop("a")
        output.complete(0)
        assertEquals(listOf("vibrate", "cancel", "release 0"), output.events)
    }

    @Test fun repeatedCallerAndLateCompletionCannotStopOrStartTheWrongRing() {
        player.start("a", plan())
        player.start("b", plan())
        output.complete(1)
        player.stop("a")
        output.complete(0)
        assertEquals(listOf("vibrate", "cancel", "vibrate", "start 1", "release 0"), output.events)
        player.stop("b")
        assertEquals(setOf("cancel", "release 1"), output.events.takeLast(2).toSet())
    }

    @Test fun evenTheSameHandleCanHaveANewRingingInterval() {
        player.start("a", plan())
        player.stop("a")
        player.start("a", plan())
        output.complete(0)
        output.complete(1)
        assertFalse("start 0" in output.events)
        assertTrue("start 1" in output.events)
    }

    @Test fun mutedWhileLoadingOrFailedStartDoesNotLeakTheTone() {
        player.start("a", plan())
        output.audible = false
        output.complete(0)
        assertFalse("start 0" in output.events)
        assertTrue("release 0" in output.events)
        output.audible = true
        player.start("b", plan())
        output.complete(1, fail = true)
        player.stop("b")
        assertEquals(1, output.events.count { it == "release 1" })
        assertEquals(2, output.events.count { it == "cancel" })
    }

    @Test fun aSystemRingStopsAnyPreviousOwnRingAndNeverStartsAnother() {
        player.start("a", plan())
        output.complete(0)
        player.start("b", plan(filter = NotificationManager.INTERRUPTION_FILTER_PRIORITY))
        assertEquals(1, output.ready.size)
        assertEquals(setOf("cancel", "release 0"), output.events.takeLast(2).toSet())
    }

    @Test fun voiceOnlyVibratesUntilStopWithoutLoadingAnyRingtone() {
        player.start("a", plan(announceMode = AnnounceMode.VOICE_ONLY))
        player.stop("a")
        assertEquals(listOf("vibrate", "cancel"), output.events)
        assertTrue(output.ready.isEmpty())
    }
}
