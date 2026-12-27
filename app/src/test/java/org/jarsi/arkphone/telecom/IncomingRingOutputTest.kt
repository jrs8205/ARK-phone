package org.jarsi.arkphone.telecom

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.VibrationAttributes
import android.os.Vibrator
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class IncomingRingOutputTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val vibrator = shadowOf(context.getSystemService(Vibrator::class.java))

    @Test fun ownLoopUsesSystemRingtoneRingUsageAndTemporaryFocus() = runTest {
        audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
        audio.setStreamVolume(AudioManager.STREAM_RING, 5, 0)
        Settings.System.putString(context.contentResolver, Settings.System.RINGTONE, "content://media/audio/8")
        val source = DataSource.toDataSource(context, Settings.System.DEFAULT_RINGTONE_URI)
        ShadowMediaPlayer.addMediaInfo(source, ShadowMediaPlayer.MediaInfo(5000, 0))
        var created: MediaPlayer? = null
        ShadowMediaPlayer.setCreateListener { player, _ -> created = player }
        val output = AndroidRingOutput(context, this, StandardTestDispatcher(testScheduler))
        val ring = IncomingRingPlayer(output)
        ring.start("a", RingPlan(RingPath.APP, true, true))
        testScheduler.runCurrent()
        val player = requireNotNull(created)
        assertTrue(player.isPlaying)
        assertTrue(player.isLooping)
        assertEquals(source, shadowOf(player).dataSource)
        assertEquals(AudioAttributes.USAGE_NOTIFICATION_RINGTONE, shadowOf(player).audioAttributes.usage)
        val request = shadowOf(audio).lastAudioFocusRequest.audioFocusRequest
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, request.focusGain)
        assertEquals(AudioAttributes.USAGE_NOTIFICATION_RINGTONE, request.audioAttributes.usage)
        assertTrue(vibrator.isVibrating)
        assertEquals(0, vibrator.repeat)
        val attrs = vibrator.vibrationAttributesFromLastVibration as VibrationAttributes
        assertEquals(VibrationAttributes.USAGE_RINGTONE, attrs.usage)
        shadowOf(player).invokeErrorListener(MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
        assertSame(request, shadowOf(audio).lastAbandonedAudioFocusRequest)
        ring.stop("a")
        assertFalse(vibrator.isVibrating)
        assertEquals(ShadowMediaPlayer.State.END, shadowOf(player).state)
    }

    @Test fun aFocusRefusalDoesNotSwallowTheRingOrAbandonSomeoneElsesFocus() = runTest {
        audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
        audio.setStreamVolume(AudioManager.STREAM_RING, 5, 0)
        shadowOf(audio).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        Settings.System.putString(context.contentResolver, Settings.System.RINGTONE, "content://media/audio/8")
        val source = DataSource.toDataSource(context, Settings.System.DEFAULT_RINGTONE_URI)
        ShadowMediaPlayer.addMediaInfo(source, ShadowMediaPlayer.MediaInfo(5000, 0))
        var created: MediaPlayer? = null
        ShadowMediaPlayer.setCreateListener { player, _ -> created = player }
        val ring = IncomingRingPlayer(AndroidRingOutput(context, this, StandardTestDispatcher(testScheduler)))
        ring.start("a", RingPlan(RingPath.APP, true, false))
        testScheduler.runCurrent()
        val player = requireNotNull(created)
        assertTrue(player.isPlaying)
        ring.stop("a")
        assertEquals(ShadowMediaPlayer.State.END, shadowOf(player).state)
        assertNull(shadowOf(audio).lastAbandonedAudioFocusRequest)
    }

    @Test fun noneAsSystemRingtoneNeverStartsOrDucks() = runTest {
        Settings.System.putString(context.contentResolver, Settings.System.RINGTONE, null)
        val output = AndroidRingOutput(context, this, StandardTestDispatcher(testScheduler))
        var loaded = false
        output.prepare { loaded = true }
        testScheduler.runCurrent()
        assertFalse(loaded)
        assertNull(shadowOf(audio).lastAudioFocusRequest)
    }

    @Test @Config(sdk = [29])
    fun preTiramisuUsesRingtoneAudioAttributesForVibration() = runTest {
        val output = AndroidRingOutput(context, this)
        output.vibrate()
        assertTrue(vibrator.isVibrating)
        assertEquals(AudioAttributes.USAGE_NOTIFICATION_RINGTONE, vibrator.audioAttributesFromLastVibration?.usage)
        output.stopVibrating()
        assertFalse(vibrator.isVibrating)
    }
}
