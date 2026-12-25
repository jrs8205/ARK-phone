package org.jarsi.arkphone.messaging

import android.content.Context
import android.net.Uri
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.ui.conversation.ConversationActivity
import javax.inject.Inject
import javax.inject.Singleton

/** Opens the in-app conversation for a number, resolving its thread first. */
@Singleton
class MessagingNavigator @Inject constructor(
    @ApplicationContext private val appContext: Context,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    fun openConversation(context: Context, number: String) =
        openConversation(context, listOf(number))

    /** Several recipients resolve to the shared group thread; a shared or
     *  prefilled body and image land in the conversation composer. */
    fun openConversation(
        context: Context,
        numbers: List<String>,
        initialBody: String? = null,
        initialImage: Uri? = null,
        fromLocalRow: Boolean = false,
        fromKeypad: Boolean = false,
        onFailure: (() -> Unit)? = null,
    ) {
        // Contact cards hand over display formatting; the send side resolves
        // its provider thread from normalized numbers, so the opened thread
        // must come from the same set or the sent message lands in a
        // parallel conversation.
        // Local rows already hold the provider's canonical addresses. A sender ID
        // must never turn into a different thread via keypad-letter conversion.
        val recipients = numbers
            .map { if (fromLocalRow) it else PhoneNumberUtils.normalizeNumber(it) }
            .filter { it.isNotBlank() }
        if (recipients.isEmpty()) {
            onFailure?.invoke()
            return
        }
        scope.launch {
            val threadId = withContext(ioDispatcher) {
                runCatching {
                    if (recipients.size == 1) {
                        Telephony.Threads.getOrCreateThreadId(appContext, recipients.single())
                    } else {
                        Telephony.Threads.getOrCreateThreadId(appContext, recipients.toSet())
                    }
                }.getOrNull()
            }
            if (threadId == null || (threadId < 0 && onFailure != null)) {
                onFailure?.invoke()
                return@launch
            }
            runCatching {
                val intent = ConversationActivity.intent(context, threadId, initialBody, initialImage)
                if (fromKeypad) intent.putExtra(ConversationActivity.EXTRA_KEYPAD, true)
                if (context !is android.app.Activity) {
                    // Starting from a non-activity context (the sharing
                    // activity died mid-share) is refused without a task.
                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }.onFailure { onFailure?.invoke() }
        }
    }
}
