package org.jarsi.arkphone.messaging

import android.net.Uri
import org.jarsi.arkphone.data.ScheduledSms

/** Sends one text to one recipient with the default or chosen SIM
 *  and records it in the provider. */
interface SmsSender {
    /** Returns the provider row URI, or null when the send could not start. */
    suspend fun send(address: String, body: String): Uri?

    /** Use the chosen active subscription for both storage and transport. */
    suspend fun send(address: String, body: String, subscriptionId: Int): Uri?

    /** Bind the provider row and all part callbacks durably before calling the radio. */
    suspend fun sendScheduled(row: ScheduledSms, prepare: suspend (Long, Int) -> Unit)

    /** Removes a failed outgoing row so its resend does not duplicate it. */
    suspend fun discardFailed(messageId: Long)
}
