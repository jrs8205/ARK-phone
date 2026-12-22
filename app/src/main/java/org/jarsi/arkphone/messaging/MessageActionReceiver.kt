package org.jarsi.arkphone.messaging

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.core.app.RemoteInput
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.MessagesRepository
import org.jarsi.arkphone.data.SimRepository
import org.jarsi.arkphone.di.ApplicationScope

/** What one notification-action tap does, testable without a receiver. */
class MessageActionHandler @Inject constructor(
    private val smsSender: SmsSender,
    private val mmsSender: MmsSender,
    private val messagesRepository: MessagesRepository,
    private val messageNotifier: MessageNotifier,
    private val sims: SimRepository,
) {

    suspend fun handle(
        action: String?,
        threadId: Long,
        replyText: String?,
        subscriptionId: Int = -1,
    ) {
        if (action != MessageActionReceiver.ACTION_MESSAGE_REPLY &&
            action != MessageActionReceiver.ACTION_MESSAGE_MARK_READ
        ) {
            return
        }
        if (threadId < 0) return
        if (action == MessageActionReceiver.ACTION_MESSAGE_REPLY && !replyText.isNullOrBlank()) {
            val recipients =
                runCatching { messagesRepository.recipients(threadId) }.getOrDefault(emptyList())
            when {
                // A group reply is a group MMS even when it is only text — an
                // SMS to one member would fork the thread into a 1:1
                // conversation (same rule as the in-app reply).
                recipients.size > 1 ->
                    mmsSender.send(recipients, replyText.trim(), null, subscriptionId)
                recipients.size == 1 -> {
                    if (subscriptionId >= 0 && sims.activeSims().any { it.subscriptionId == subscriptionId }) {
                        smsSender.send(recipients.single(), replyText.trim(), subscriptionId)
                    } else {
                        smsSender.send(recipients.single(), replyText.trim())
                    }
                }
                // The membership lookup failed: a blind SMS to the sender
                // forks a group into a 1:1 thread, and clearing the
                // notification would pass the swallowed reply off as sent.
                else -> return
            }
        }
        messagesRepository.markThreadRead(threadId)
        messageNotifier.cancelThread(threadId)
        messagesRepository.refresh()
    }
}

/** The text the user typed into the notification's inline reply, if any. */
internal fun replyTextFrom(intent: Intent): String? =
    RemoteInput.getResultsFromIntent(intent)
        ?.getCharSequence(MessageActionReceiver.KEY_REPLY_TEXT)
        ?.toString()

// The platform only enforces action authentication from API 31. Check again at the actual copy.
internal fun handleCopyAction(context: Context, intent: Intent) {
    if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return
    val code = intent.getStringExtra(MessageActionReceiver.EXTRA_CODE) ?: return
    if (code.length !in 4..8 || !code.all { it in '0'..'9' }) return
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText("", code)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    clipboard.setPrimaryClip(clip)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, R.string.code_copied, Toast.LENGTH_SHORT).show()
    }
}

/** Handles the message notification's inline reply and mark-read taps. */
@AndroidEntryPoint
class MessageActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_COPY_CODE = "org.jarsi.arkphone.action.COPY_CODE"
        const val EXTRA_CODE = "org.jarsi.arkphone.extra.CODE"
        const val ACTION_MESSAGE_REPLY = "org.jarsi.arkphone.action.MESSAGE_REPLY"
        const val ACTION_MESSAGE_MARK_READ = "org.jarsi.arkphone.action.MESSAGE_MARK_READ"
        const val EXTRA_THREAD_ID = "org.jarsi.arkphone.extra.THREAD_ID"
        const val EXTRA_SUBSCRIPTION_ID = "org.jarsi.arkphone.extra.SUBSCRIPTION_ID"
        const val KEY_REPLY_TEXT = "org.jarsi.arkphone.extra.REPLY_TEXT"
    }

    @Inject lateinit var handler: MessageActionHandler

    @Inject @ApplicationScope lateinit var scope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_COPY_CODE) return handleCopyAction(context, intent)
        val pendingResult = goAsync()
        scope.launch {
            try {
                handler.handle(
                    action = intent.action,
                    threadId = intent.getLongExtra(EXTRA_THREAD_ID, -1L),
                    replyText = replyTextFrom(intent),
                    subscriptionId = intent.getIntExtra(EXTRA_SUBSCRIPTION_ID, -1),
                )
            } finally {
                pendingResult?.finish()
            }
        }
    }
}
