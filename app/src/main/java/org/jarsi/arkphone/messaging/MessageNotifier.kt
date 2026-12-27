package org.jarsi.arkphone.messaging

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.app.TaskStackBuilder
import dagger.hilt.android.qualifiers.ApplicationContext
import org.jarsi.arkphone.MainActivity
import org.jarsi.arkphone.R
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.ui.conversation.ConversationActivity
import org.jarsi.arkphone.util.preferSmallIcon
import javax.inject.Inject
import javax.inject.Singleton

/** Posts and clears the per-thread new-message notifications. */
interface MessageNotifier {
    fun notifyMessage(
        threadId: Long,
        address: String,
        displayName: String?,
        body: String,
        timestampMillis: Long,
        subscriptionId: Int = -1,
        /** The member roster of a group thread; null for a 1:1. */
        conversationTitle: String? = null,
        verificationCode: String? = null,
    )

    fun cancelThread(threadId: Long)
}

@Singleton
class AndroidMessageNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) : MessageNotifier {

    companion object {
        const val CHANNEL_MESSAGES = "messages"

        fun notificationIdFor(threadId: Long): Int = (10_000 + threadId % 10_000).toInt()
    }

    override fun notifyMessage(
        threadId: Long,
        address: String,
        displayName: String?,
        body: String,
        timestampMillis: Long,
        subscriptionId: Int,
        conversationTitle: String?,
        verificationCode: String?,
    ) {
        ensureChannel()
        val self = Person.Builder()
            .setName(context.getString(R.string.message_notification_self))
            .build()
        val sender = Person.Builder()
            .setName(displayName?.takeIf { it.isNotBlank() } ?: address)
            .build()
        val style = NotificationCompat.MessagingStyle(self)
            .addMessage(body, timestampMillis, sender)
        conversationTitle?.let {
            // Without the group flag the notification presents as a plain
            // 1:1 from the sender and every other member stays invisible.
            style.setConversationTitle(it)
            style.setGroupConversation(true)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification_message)
            .preferSmallIcon()
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(openThreadIntent(threadId))
            .addAction(replyAction(threadId, subscriptionId))
            .addAction(markReadAction(threadId))
        if (verificationCode != null) builder.addAction(copyAction(threadId, verificationCode))
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            val notification = builder.build()
            @Suppress("MissingPermission")
            NotificationManagerCompat.from(context).notify(notificationIdFor(threadId), notification)
            if (DIAG) record(E.notification_message_post) {
                num(K.id, notificationIdFor(threadId))
                channel(notification.channelId)
                num(K.flags, notification.flags)
            }
        }
    }

    override fun cancelThread(threadId: Long) {
        NotificationManagerCompat.from(context).cancel(notificationIdFor(threadId))
        if (DIAG) record(E.notification_message_cancel) { num(K.id, notificationIdFor(threadId)) }
    }

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_MESSAGES,
            context.getString(R.string.notification_channel_messages),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            setShowBadge(true)
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun replyAction(threadId: Long, subscriptionId: Int): NotificationCompat.Action {
        val remoteInput = RemoteInput.Builder(MessageActionReceiver.KEY_REPLY_TEXT)
            .setLabel(context.getString(R.string.message_reply))
            .build()
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            "reply-$threadId".hashCode(),
            actionIntent(MessageActionReceiver.ACTION_MESSAGE_REPLY, threadId)
                // The reply must leave over the SIM the message arrived on;
                // the default messaging SIM can be the other one.
                .putExtra(MessageActionReceiver.EXTRA_SUBSCRIPTION_ID, subscriptionId),
            // Mutability is what lets the system attach the typed reply.
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        return NotificationCompat.Action.Builder(
            0,
            context.getString(R.string.message_reply),
            pendingIntent,
        )
            .addRemoteInput(remoteInput)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .build()
    }

    private fun copyAction(threadId: Long, code: String): NotificationCompat.Action {
        val intent = actionIntent(MessageActionReceiver.ACTION_COPY_CODE, threadId)
            .putExtra(MessageActionReceiver.EXTRA_CODE, code)
        val pending = PendingIntent.getBroadcast(
            context, "copy-code-$threadId".hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
        )
        return NotificationCompat.Action.Builder(0, context.getString(R.string.copy_code), pending)
            .setAuthenticationRequired(true)
            .build()
    }

    private fun markReadAction(threadId: Long): NotificationCompat.Action {
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            "mark-read-$threadId".hashCode(),
            actionIntent(MessageActionReceiver.ACTION_MESSAGE_MARK_READ, threadId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action.Builder(
            0,
            context.getString(R.string.message_mark_read),
            pendingIntent,
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .build()
    }

    private fun actionIntent(action: String, threadId: Long): Intent =
        Intent(context, MessageActionReceiver::class.java)
            .setAction(action)
            .putExtra(MessageActionReceiver.EXTRA_THREAD_ID, threadId)

    /** Back from the opened thread lands on the app's main screen. */
    private fun openThreadIntent(threadId: Long): PendingIntent =
        TaskStackBuilder.create(context)
            .addNextIntent(Intent(context, MainActivity::class.java))
            .addNextIntent(ConversationActivity.intent(context, threadId))
            .getPendingIntent(
                notificationIdFor(threadId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )!!
}
