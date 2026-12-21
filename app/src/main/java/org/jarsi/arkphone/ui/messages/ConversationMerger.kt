package org.jarsi.arkphone.ui.messages

import org.jarsi.arkphone.data.MessageDraft
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.model.Conversation
import org.jarsi.arkphone.data.LocalRecipientKeys

/** Local-only rows have stable negative UI keys, never passed to Telephony. */
internal class ConversationMerger {
    private val ids = mutableMapOf<String, Long>()

    fun merge(
        threads: List<Conversation>,
        drafts: List<MessageDraft>,
        schedules: List<ScheduledSms>,
        region: String,
    ): List<ConversationItem> {
        val keys = LocalRecipientKeys(drafts, schedules, region)
        val remaining = drafts.associateBy { it.key }.toMutableMap()
        val pending = schedules.groupBy { it.key }.toMutableMap()
        fun item(thread: Conversation, key: String): ConversationItem {
            val draft = remaining.remove(key)
            val scheduled = pending.remove(key).orEmpty()
            val conversation = thread.copy(
                snippet = draft?.body ?: thread.snippet,
                timestampMillis = maxOf(thread.timestampMillis, draft?.updatedAt ?: 0L),
            )
            return ConversationItem(conversation, "", null, thread.addresses.size > 1, key, draft != null, scheduled.isNotEmpty())
        }
        val result = threads.map { item(it, keys.resolve(it.addresses)) }.toMutableList()
        for (key in remaining.keys + pending.keys) {
            val draft = remaining[key]
            val sms = pending[key]?.firstOrNull()
            val id = ids.getOrPut(key) { -1L - ids.size }
            val addresses = draft?.addresses ?: listOf(checkNotNull(sms).address)
            result += item(Conversation(id, addresses, sms?.body, sms?.updatedAt ?: 0L, false), key)
        }
        return result.sortedByDescending { it.conversation.timestampMillis }
    }
}
