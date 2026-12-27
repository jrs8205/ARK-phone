package org.jarsi.arkphone.messaging

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.os.Build
import android.provider.Telephony
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.ScheduleState
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.SimRepository
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.ui.conversation.ConversationActivity
import org.jarsi.arkphone.util.PermissionChecker

@Singleton
class AndroidScheduleDevice @Inject constructor(
    @ApplicationContext private val context: Context,
    private val permissions: PermissionChecker,
    private val role: SmsRole,
    private val sims: SimRepository,
) : ScheduleDevice {
    private val alarms get() = context.getSystemService(AlarmManager::class.java)
    private val notifications get() = NotificationManagerCompat.from(context)
    private val localId by lazy {
        val file = File(context.noBackupFilesDir, "schedule-installation")
        val existing = file.takeIf { it.isFile }?.readText()
        if (existing != null && existing.length == 36) existing else {
            UUID.randomUUID().toString().also { file.writeText(it) }
        }
    }

    override fun installation() = localId

    override fun exactAllowed() = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()

    override suspend fun canSend(subscriptionId: Int) =
        role.isHeld() && permissions.has(Manifest.permission.SEND_SMS) &&
            sims.activeSims().any { it.subscriptionId == subscriptionId && subscriptionId >= 0 }

    @SuppressLint("ScheduleExactAlarm") // Also checked by the engine. A revocation rolls back save().
    override fun arm(row: ScheduledSms, at: Long) {
        check(exactAllowed())
        alarms.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP, at, ScheduleReceiver.action(context, row, ScheduleReceiver.WAKE),
        )
    }

    override fun disarm(row: ScheduledSms) {
        runCatching { alarms.cancel(ScheduleReceiver.action(context, row, ScheduleReceiver.WAKE)) }
    }

    override fun interruptedProviderId(row: ScheduledSms): Long? {
        if (row.installation != installation() || row.state != ScheduleState.CLAIMED) return null
        // Never pick a similar message by body alone or guess among multiple candidates.
        val args = arrayOf(row.address, row.body, row.subscriptionId.toString(), row.updatedAt.toString(),
            Telephony.Sms.MESSAGE_TYPE_OUTBOX.toString())
        return runCatching {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                "address = ? AND body = ? AND sub_id = ? AND date = ? AND type = ?", args, null,
            )?.use { cursor ->
                if (cursor.count == 1 && cursor.moveToFirst()) cursor.getLong(0) else null
            }
        }.getOrNull()
    }

    override fun provider(row: ScheduledSms, result: ProviderResult) {
        val id = row.providerId ?: return
        if (row.installation != installation()) return
        val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id)
        val match = "address = ? AND body = ? AND sub_id = ? AND type IN (?,?)"
        val args = arrayOf(row.address, row.body, row.subscriptionId.toString(),
            Telephony.Sms.MESSAGE_TYPE_OUTBOX.toString(), Telephony.Sms.MESSAGE_TYPE_FAILED.toString())
        runCatching {
            if (result == ProviderResult.REMOVE) {
                context.contentResolver.delete(uri, match, args)
            } else {
                val type = if (result == ProviderResult.SENT) Telephony.Sms.MESSAGE_TYPE_SENT
                    else Telephony.Sms.MESSAGE_TYPE_FAILED
                val values = ContentValues().apply { put(Telephony.Sms.TYPE, type) }
                context.contentResolver.update(uri, values, match, args)
            }
        }
    }

    override fun dismiss(row: ScheduledSms) {
        if (DIAG) record(E.notification_schedule_cancel) {
            num(K.id, 0)
            localId(row.id)
        }
        runCatching { notifications.cancel(row.id, 0) }
    }

    @SuppressLint("MissingPermission")
    override fun notifyUser(row: ScheduledSms) {
        if (!notifications.areNotificationsEnabled()) return
        runCatching {
            val channel = "scheduled_messages"
            notifications.createNotificationChannel(NotificationChannel(
                channel, context.getString(R.string.schedule_clock), NotificationManager.IMPORTANCE_HIGH,
            ))
            val unknown = row.state == ScheduleState.UNKNOWN
            val restored = row.state == ScheduleState.RESTORED
            val title = when {
                unknown -> R.string.schedule_unknown
                restored -> R.string.schedule_restore
                else -> R.string.schedule_not_sent
            }
            val builder = NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notification_message)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentTitle(context.getString(title))
                .setContentText(row.address)
                .setAutoCancel(true)
            val thread = runCatching { Telephony.Threads.getOrCreateThreadId(context, row.address) }.getOrNull()
            fun open(edit: Boolean): PendingIntent {
                val intent = if (thread == null) Intent(context, org.jarsi.arkphone.MainActivity::class.java)
                    else ConversationActivity.intent(context, thread)
                        .putExtra(ConversationActivity.EXTRA_EDIT_ID, row.id.takeIf { edit })
                intent.data = "arkphone://scheduled/${row.id}/${row.revision}/$edit".toUri()
                return PendingIntent.getActivity(context, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            builder.setContentIntent(open(false))
            if (!restored) {
                builder.addAction(0, context.getString(if (unknown) R.string.schedule_again else R.string.schedule_now),
                    ScheduleReceiver.action(context, row, ScheduleReceiver.SEND))
            }
            if (unknown) builder.addAction(0, context.getString(R.string.common_cancel),
                ScheduleReceiver.action(context, row, ScheduleReceiver.CANCEL))
            else builder.addAction(0, context.getString(R.string.schedule_edit), open(true))
            val notification = builder.build()
            notifications.notify(row.id, 0, notification)
            if (DIAG) record(E.notification_schedule_post) {
                num(K.id, 0)
                channel(notification.channelId)
                num(K.flags, notification.flags)
                localId(row.id)
            }
        }
    }
}
