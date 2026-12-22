package org.jarsi.arkphone.messaging

import android.content.Intent
import org.jarsi.arkphone.data.model.Message

/** Plain text for both Copy and Share, in the order supplied by the conversation. */
internal fun messageText(messages: List<Message>): String? =
    messages.asSequence()
        .mapNotNull { it.body?.takeIf(String::isNotBlank) }
        .joinToString("\n")
        .takeIf(String::isNotEmpty)

interface MessageSharer {
    /** A share intent for the given messages, or null when nothing is shareable. */
    suspend fun shareIntent(messages: List<Message>): Intent?
}
