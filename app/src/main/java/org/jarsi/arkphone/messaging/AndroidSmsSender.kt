package org.jarsi.arkphone.messaging

import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.di.IoDispatcher

@Singleton
class AndroidSmsSender @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : SmsSender {

    override suspend fun send(address: String, body: String): Uri? = withContext(ioDispatcher) {
        runCatching { submit(address, body, defaultMessagingSubscriptionId()) }.getOrNull()
    }

    override suspend fun send(address: String, body: String, subscriptionId: Int): Uri? =
        withContext(ioDispatcher) {
            runCatching { submit(address, body, subscriptionId) }.getOrNull()
        }

    override suspend fun sendScheduled(row: ScheduledSms, prepare: suspend (Long, Int) -> Unit) {
        require(row.subscriptionId >= 0)
        withContext(ioDispatcher) { submit(row.address, row.body, row.subscriptionId, row, prepare) }
    }

    private suspend fun submit(
        address: String,
        body: String,
        subscription: Int,
        scheduled: ScheduledSms? = null,
        prepare: suspend (Long, Int) -> Unit = { _, _ -> },
    ): Uri {
        val manager = context.smsManagerFor(subscription)
        val parts = manager.divideMessage(body)
        check(parts.isNotEmpty())
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address)
            put(Telephony.Sms.BODY, body)
            // Match the durable claim even if the process dies before insert returns its URI.
            put(Telephony.Sms.DATE, scheduled?.updatedAt ?: System.currentTimeMillis())
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
            if (subscription >= 0) put(Telephony.Sms.SUBSCRIPTION_ID, subscription)
            put(Telephony.Sms.THREAD_ID, Telephony.Threads.getOrCreateThreadId(context, address))
        }
        val uri = checkNotNull(context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values))
        val sent = ArrayList<PendingIntent?>(parts.size)
        val delivered = ArrayList<PendingIntent?>(parts.size)
        try {
            for (index in parts.indices) {
                val last = index == parts.lastIndex
                sent += when {
                    scheduled != null -> ScheduleReceiver.report(context, scheduled, ContentUris.parseId(uri), index)
                    last -> statusIntent(ACTION_SMS_SENT, uri)
                    else -> null
                }
                delivered += if (last) statusIntent(ACTION_SMS_DELIVERED, uri, mutable = true) else null
            }
            prepare(ContentUris.parseId(uri), parts.size)
        } catch (e: Exception) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw e
        }
        try {
            manager.sendMultipartTextMessage(address, null, parts, sent, delivered)
        } catch (e: Exception) {
            if (scheduled != null) throw e // The engine reports uncertain handoff separately.
            context.contentResolver.update(uri, ContentValues().apply {
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_FAILED)
            }, null, null)
        }
        return uri
    }

    override suspend fun discardFailed(messageId: Long) {
        withContext(ioDispatcher) {
            runCatching {
                context.contentResolver.delete(
                    ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, messageId),
                    null,
                    null,
                )
            }
        }
    }

    private fun statusIntent(action: String, rowUri: Uri, mutable: Boolean = false): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            rowUri.hashCode(),
            Intent(action, rowUri, context, SmsSendStatusReceiver::class.java),
            if (mutable) {
                // The delivery intent must stay mutable and reusable: the
                // system skips fillIn on an immutable one — dropping the
                // status-report PDU — and an SMSC may report "still trying"
                // before the final outcome.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE or
                    PendingIntent.FLAG_ONE_SHOT
            },
        )
}
