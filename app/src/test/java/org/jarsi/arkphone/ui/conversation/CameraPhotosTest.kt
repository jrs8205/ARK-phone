package org.jarsi.arkphone.ui.conversation

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.content.Intent
import android.provider.MediaStore
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraPhotosTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val dir get() = File(app.cacheDir, "mms/camera")
    // AndroidX FileProvider expects slash-separated Android paths, unlike the Windows host.
    private fun testUri(file: File): Uri {
        assertEquals(dir, file.parentFile)
        return Uri.parse("content://org.jarsi.arkphone.mms/mms/camera/${file.name}")
    }

    private fun file(uri: Uri) = File(dir, requireNotNull(uri.lastPathSegment))

    @Test
    fun providerUriIsPrivateAndCancelAndEmptySuccessBothCleanUp() = runTest {
        val camera = CameraPhotos(dir, SavedStateHandle(), this, StandardTestDispatcher(testScheduler), ::testUri)
        val permissions = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        assertFalse(permissions.requestedPermissions.orEmpty().contains(Manifest.permission.CAMERA))
        val shot = requireNotNull(camera.begin())
        assertEquals("content", shot.scheme)
        val provider = requireNotNull(app.packageManager.resolveContentProvider(shot.authority!!, 0))
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        val intent = CapturePhoto.createIntent(app, shot)
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intent.action)
        assertEquals(shot, intent.clipData!!.getItemAt(0).uri)
        assertEquals(shot, androidx.core.content.IntentCompat.getParcelableExtra(intent, MediaStore.EXTRA_OUTPUT, Uri::class.java))
        assertTrue(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(file(shot).isFile)
        file(shot).writeBytes(byteArrayOf(1))
        assertNull(camera.complete(false))
        val empty = requireNotNull(camera.begin())
        assertNotEquals(shot, empty)
        assertNull(camera.complete(true))
        testScheduler.runCurrent()
        assertFalse(file(shot).exists())
        assertFalse(file(empty).exists())
        assertNull(camera.attachedUri)
    }

    @Test
    fun pendingAndAttachedCameraNamesSurviveRecreationAndReplacementCleansOnlyOurFile() = runTest {
        val state = SavedStateHandle()
        fun snapshot(handle: SavedStateHandle) = SavedStateHandle(handle.keys().associateWith { handle.get<String>(it) })
        val camera = CameraPhotos(dir, state, this, StandardTestDispatcher(testScheduler), ::testUri)
        val shot = requireNotNull(camera.begin())
        file(shot).writeBytes(byteArrayOf(1))
        val secondState = snapshot(state)
        val second = CameraPhotos(dir, secondState, this, StandardTestDispatcher(testScheduler), ::testUri)
        assertEquals(shot, second.complete(true))
        assertEquals(shot, second.attachedUri)
        val third = CameraPhotos(dir, snapshot(secondState), this, StandardTestDispatcher(testScheduler), ::testUri)
        assertEquals(shot, third.attachedUri)
        third.removeAttachment()
        testScheduler.runCurrent()
        assertFalse(file(shot).exists())
    }

    @Test
    fun activeAndInFlightPhotosSurviveSweepAndExitUntilTheSendFinishes() = runTest {
        fun camera() = CameraPhotos(dir, SavedStateHandle(), this, StandardTestDispatcher(testScheduler), ::testUri)
        val first = camera()
        val shot = requireNotNull(first.begin())
        file(shot).writeBytes(byteArrayOf(1))
        first.complete(true)
        file(shot).setLastModified(1)
        val orphan = File(dir, "capture-00000000-0000-0000-0000-000000000001.jpg")
        orphan.writeText("unused")
        orphan.setLastModified(1)
        val second = camera()
        testScheduler.runCurrent()
        assertTrue(file(shot).exists())
        assertFalse(orphan.exists())
        val sending = requireNotNull(first.takeForSend())
        first.finishSend(sending, restore = true)
        assertEquals(shot, first.attachedUri)
        first.takeForSend()
        first.close()
        testScheduler.runCurrent()
        assertTrue(file(shot).exists())
        first.finishSend(sending, restore = true)
        testScheduler.runCurrent()
        assertFalse(file(shot).exists())
        val last = requireNotNull(second.begin())
        file(last).writeBytes(byteArrayOf(2))
        second.complete(true)
        second.close()
        testScheduler.runCurrent()
        assertFalse(file(last).exists())
    }
}
