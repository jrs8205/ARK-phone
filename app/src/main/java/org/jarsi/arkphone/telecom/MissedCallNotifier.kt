package org.jarsi.arkphone.telecom

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.CallLog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.net.toUri
import android.telecom.TelecomManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.MainActivity
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.ContactsRepository
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.util.preferSmallIcon
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the app's missed-call notification. The system suppresses its own once
 * the default dialer declares a receiver for the missed-call broadcast, so
 * this is the only surface the user sees; its channel badges the launcher icon.
 */
@Singleton
class MissedCallNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val contactsRepository: ContactsRepository,
    private val blockedCallNotifier: BlockedCallNotifier,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        const val CHANNEL_MISSED = "missed_calls"
        const val NOTIFICATION_ID = 2
        const val ACTION_CALL_BACK = "org.jarsi.arkphone.action.CALL_BACK"
        const val ACTION_MISSED_DISMISSED = "org.jarsi.arkphone.action.MISSED_DISMISSED"
        const val EXTRA_NUMBER = "org.jarsi.arkphone.extra.NUMBER"
    }

    /** True while the app's own screens are in front: a missed call that
     *  lands then is already in view and is acknowledged as it lands. */
    @Volatile
    private var callLogInFront = false

    /** The main screen resumed: everything missed so far is seen, and so is
     *  whatever lands while it stays in front. An ARK row held for the
     *  carrier-fallback window used to land unread here, with a notification
     *  over the very list the user was looking at. */
    fun onCallLogShown(onDone: () -> Unit = {}) {
        callLogInFront = true
        onCallLogSeen(onDone)
    }

    fun onCallLogHidden() {
        callLogInFront = false
    }

    fun onMissedCallsChanged(count: Int, number: String?, onDone: () -> Unit = {}) {
        if (count <= 0) {
            cancelNotification()
            onDone()
            return
        }
        if (callLogInFront) {
            onCallLogSeen(onDone)
            return
        }
        // A voicemail-mode block rings out as a platform "missed call". The
        // user asked for silence, so a lone missed call that matches a fresh
        // block is not surfaced. The check is limited to count == 1 because
        // the platform only names the number then.
        if (count == 1 && blockedCallNotifier.wasRecentlyBlocked(number)) {
            onDone()
            return
        }
        scope.launch {
            val match = number?.let { contactsRepository.lookupContact(it) }
            val largeIcon = match?.photoUri?.let { loadBitmap(it) }
            postNotification(count, number, match?.displayName, largeIcon)
            onDone()
        }
    }

    /** Clears the notification and marks the missed calls seen in the system
     *  call log. Telecom skips its own call-log clearing when the default
     *  dialer manages the notification, and re-broadcasts every row still
     *  new=1 after a reboot — writing the flags here is this app's job. */
    // Lint only knows the MODIFY_PHONE_STATE route; the default dialer may call
    // cancelMissedCallsNotification without it, and runCatching guards the rest.
    @SuppressLint("MissingPermission")
    fun onCallLogSeen(onDone: () -> Unit = {}) {
        cancelNotification()
        scope.launch(ioDispatcher) {
            runCatching {
                context.contentResolver.update(
                    CallLog.Calls.CONTENT_URI,
                    ContentValues().apply {
                        put(CallLog.Calls.NEW, 0)
                        put(CallLog.Calls.IS_READ, 1)
                    },
                    CallLog.Calls.TYPE + " = ? AND (" +
                        CallLog.Calls.NEW + " = 1 OR " + CallLog.Calls.IS_READ + " = 0)",
                    arrayOf(CallLog.Calls.MISSED_TYPE.toString()),
                )
            }
            runCatching {
                context.getSystemService(TelecomManager::class.java)?.cancelMissedCallsNotification()
            }
            onDone()
        }
    }

    private fun postNotification(count: Int, number: String?, displayName: String?, largeIcon: Bitmap?) {
        ensureChannel()
        val caller = displayName?.takeIf { it.isNotBlank() }
            ?: number
            ?: context.getString(R.string.incall_unknown_caller)
        val openApp = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_MISSED)
            .setSmallIcon(R.drawable.ic_notification_call)
            .preferSmallIcon()
            .setContentTitle(
                context.resources.getQuantityString(
                    R.plurals.notification_missed_calls_title, count, count,
                ),
            )
            .setContentText(caller)
            .setLargeIcon(largeIcon)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setNumber(count)
            .setAutoCancel(true)
            .setContentIntent(openApp)
            // Swiping the notification away is an acknowledgement too: mark
            // the calls seen, or the platform re-posts them on the next boot.
            .setDeleteIntent(dismissIntent())
        if (number != null) {
            builder.addAction(
                0,
                context.getString(R.string.notification_missed_call_back),
                callBackIntent(number),
            )
        }
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            val notification = builder.build()
            @Suppress("MissingPermission")
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            if (DIAG) record(E.notification_missed_post) {
                num(K.id, NOTIFICATION_ID)
                channel(notification.channelId)
                num(K.flags, notification.flags)
            }
        }
    }

    private fun cancelNotification() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        if (DIAG) record(E.notification_missed_cancel) { num(K.id, NOTIFICATION_ID) }
    }

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_MISSED,
            context.getString(R.string.notification_channel_missed),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setShowBadge(true)
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun dismissIntent(): PendingIntent {
        val intent = Intent(context, CallActionReceiver::class.java)
            .setAction(ACTION_MISSED_DISMISSED)
        return PendingIntent.getBroadcast(
            context, ACTION_MISSED_DISMISSED.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun callBackIntent(number: String): PendingIntent {
        val intent = Intent(context, CallActionReceiver::class.java)
            .setAction(ACTION_CALL_BACK)
            .putExtra(EXTRA_NUMBER, number)
        return PendingIntent.getBroadcast(
            context, ACTION_CALL_BACK.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private suspend fun loadBitmap(uriString: String): Bitmap? = withContext(ioDispatcher) {
        runCatching {
            context.contentResolver.openInputStream(uriString.toUri())
                ?.use(BitmapFactory::decodeStream)
        }.getOrNull()
    }
}
