package org.jarsi.arkphone.messaging

import android.app.Application
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.os.Build
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import org.jarsi.arkphone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNotificationManager

@RunWith(RobolectricTestRunner::class)
class MessageNotifierTest {

    private lateinit var notifier: AndroidMessageNotifier
    private lateinit var shadowManager: ShadowNotificationManager

    @Test
    @Config(sdk = [29, 36], application = Application::class)
    fun copyingRequiresUnlockAndNeverDismissesOrReads() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        notifier.notifyMessage(3, "Bank", null, "OTP 012-345", 1, verificationCode = "012345")
        val actions = shadowManager.allNotifications.single().actions
        assertEquals(3, actions.size)
        val copy = actions[2]
        assertEquals("Copy code", copy.title)
        if (Build.VERSION.SDK_INT >= 31) {
            assertTrue(copy.isAuthenticationRequired)
            assertTrue(copy.actionIntent.isImmutable)
        }
        val intent = shadowOf(copy.actionIntent).savedIntent
        assertEquals(MessageActionReceiver.ACTION_COPY_CODE, intent.action)
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(true)
        handleCopyAction(app, intent)
        assertFalse(clipboard.hasPrimaryClip())
        lock.setIsDeviceLocked(false)
        handleCopyAction(app, intent)
        assertEquals("012345", clipboard.primaryClip!!.getItemAt(0).text)
        if (Build.VERSION.SDK_INT >= 33) {
            assertTrue(clipboard.primaryClipDescription!!.extras.getBoolean("android.content.extra.IS_SENSITIVE"))
        } else assertEquals("Code copied", ShadowToast.getTextOfLatestToast())
        assertEquals(1, shadowManager.allNotifications.size)
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        notifier = AndroidMessageNotifier(context)
        shadowManager = shadowOf(
            context.getSystemService(NotificationManager::class.java),
        )
    }

    @Test
    fun `message notifications carry the message icon`() {
        notifier.notifyMessage(3L, "+358441234567", "Matti", "Moro", 1_000L)
        val notification = shadowManager.allNotifications.single()
        assertEquals(R.drawable.ic_notification_message, notification.smallIcon.resId)
    }

    @Test
    fun `message rows prefer the message bubble over the launcher icon`() {
        notifier.notifyMessage(3L, "+358441234567", "Matti", "Moro", 1_000L)
        val notification = shadowManager.allNotifications.single()
        assertTrue(notification.extras.getBoolean("android.app.preferSmallIcon"))
    }

    @Test
    fun `the channel badges at high importance`() {
        notifier.notifyMessage(3L, "+358441234567", "Matti", "Moro", 1_000L)
        val channel = shadowManager.notificationChannels
            .single { (it as android.app.NotificationChannel).id == AndroidMessageNotifier.CHANNEL_MESSAGES }
            as android.app.NotificationChannel
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertTrue(channel.canShowBadge())
    }

    @Test
    fun `each thread gets its own notification id`() {
        notifier.notifyMessage(3L, "+358441234567", "Matti", "Moro", 1_000L)
        notifier.notifyMessage(4L, "+358400000000", null, "Terve", 2_000L)
        assertEquals(2, shadowManager.allNotifications.size)
        assertTrue(shadowManager.getNotification(AndroidMessageNotifier.notificationIdFor(3L)) != null)
        assertTrue(shadowManager.getNotification(AndroidMessageNotifier.notificationIdFor(4L)) != null)
    }

    @Test
    fun `the notification carries reply and mark read actions`() {
        notifier.notifyMessage(3L, "+358441234567", "Matti", "Moro", 1_000L)
        val notification =
            shadowManager.getNotification(AndroidMessageNotifier.notificationIdFor(3L))
        assertEquals(2, notification.actions.size)
    }

    @Test
    fun `the reply action carries the sim the message arrived on`() {
        notifier.notifyMessage(3L, "+358441234567", "Matti", "Moro", 1_000L, subscriptionId = 5)
        val notification =
            shadowManager.getNotification(AndroidMessageNotifier.notificationIdFor(3L))
        val replyIntent = shadowOf(notification.actions.first().actionIntent).savedIntent
        assertEquals(
            5,
            replyIntent.getIntExtra(MessageActionReceiver.EXTRA_SUBSCRIPTION_ID, -1),
        )
    }

    @Test
    fun `a group notification carries the group title and flag`() {
        notifier.notifyMessage(
            3L, "+358441234567", "Matti", "Moro", 1_000L,
            conversationTitle = "Matti, +358400000000",
        )
        val notification =
            shadowManager.getNotification(AndroidMessageNotifier.notificationIdFor(3L))
        val style =
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
        assertTrue(style.isGroupConversation)
        assertEquals("Matti, +358400000000", style.conversationTitle.toString())
    }

    @Test
    fun `a one to one notification stays a plain conversation`() {
        notifier.notifyMessage(3L, "+358441234567", "Matti", "Moro", 1_000L)
        val notification =
            shadowManager.getNotification(AndroidMessageNotifier.notificationIdFor(3L))
        val style =
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
        assertFalse(style.isGroupConversation)
    }

    @Test
    fun `cancelling a thread removes only its notification`() {
        notifier.notifyMessage(3L, "+358441234567", "Matti", "Moro", 1_000L)
        notifier.notifyMessage(4L, "+358400000000", null, "Terve", 2_000L)
        notifier.cancelThread(3L)
        assertEquals(1, shadowManager.allNotifications.size)
    }
}
