package org.jarsi.arkphone.ui.conversation

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.BlockedNumbersRepository
import org.jarsi.arkphone.data.ContactsRepository
import org.jarsi.arkphone.data.MessagesRepository
import org.jarsi.arkphone.data.model.ContactMatch
import org.jarsi.arkphone.data.model.Message
import org.jarsi.arkphone.data.model.MessageStatus
import org.jarsi.arkphone.messaging.MessageNotifier
import org.jarsi.arkphone.messaging.MessageSharer
import org.jarsi.arkphone.messaging.MmsSender
import org.jarsi.arkphone.messaging.SmsRole
import org.jarsi.arkphone.messaging.SmsSender
import org.jarsi.arkphone.ui.messages.conversationTitle
import org.jarsi.arkphone.util.isContactNumber

/** One rendered row of the thread: a message bubble, or the day header
 *  above the first message of that day. */
sealed interface ConversationRow {
    data class DaySeparator(val epochMillis: Long) : ConversationRow
    data class MessageRow(val message: Message) : ConversationRow
}

/** Sms and mms rows live in different tables whose ids overlap; a
 *  selection key carries the table side too. */
data class MessageKey(val id: Long, val isMms: Boolean)

internal val Message.selectionKey: MessageKey get() = MessageKey(id, isMms)

internal fun dateSeparators(messages: List<Message>): List<ConversationRow> {
    val rows = mutableListOf<ConversationRow>()
    var previousDay: LocalDate? = null
    messages.forEach { message ->
        val day = Instant.ofEpochMilli(message.timestampMillis)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
        if (day != previousDay) {
            rows += ConversationRow.DaySeparator(message.timestampMillis)
            previousDay = day
        }
        rows += ConversationRow.MessageRow(message)
    }
    return rows
}

data class ConversationUiState(
    val loading: Boolean = true,
    val messages: List<Message> = emptyList(),
    val title: String = "",
    val photoUri: String? = null,
    val contactId: Long? = null,
    val lookupKey: String? = null,
    val contactPending: Boolean = false,
    /** The single other party; null for group threads. */
    val address: String? = null,
    val isGroup: Boolean = false,
    val blocked: Boolean = false,
    val canBlock: Boolean = false,
    /** The picked image waiting in the composer, as a content URI string. */
    val attachedImageUri: String? = null,
    /** False while ARK-phone is not the default SMS app. */
    val canSend: Boolean = true,
    val selectedMessageKeys: Set<MessageKey> = emptySet(),
) {
    val rows: List<ConversationRow> get() = dateSeparators(messages)
    val selectionActive: Boolean get() = selectedMessageKeys.isNotEmpty()
    val selectedMessages: List<Message>
        get() = messages.filter { it.selectionKey in selectedMessageKeys }
}

@HiltViewModel
class ConversationViewModel @Inject constructor(
    private val messagesRepository: MessagesRepository,
    private val contactsRepository: ContactsRepository,
    private val blockedNumbersRepository: BlockedNumbersRepository,
    private val smsSender: SmsSender,
    private val mmsSender: MmsSender,
    private val smsRole: SmsRole,
    private val messageSharer: MessageSharer,
    private val messageNotifier: MessageNotifier,
    val composer: MessageComposer? = null,
    private val camera: CameraPhotos? = null,
) : ViewModel() {

    private val threadId = MutableStateFlow<Long?>(null)
    private data class Lookup(val address: String, val match: ContactMatch?)
    private val contact = MutableStateFlow<Lookup?>(null)
    private val refresh = MutableStateFlow(0L)
    private val blocked = MutableStateFlow(false)
    private val canBlock = MutableStateFlow(false)
    private val attachedImage = MutableStateFlow(camera?.attachedUri)
    private val canSend = MutableStateFlow(smsRole.isHeld())
    private val recipients = MutableStateFlow<List<String>?>(null)
    private val selectedKeys = MutableStateFlow<Set<MessageKey>>(emptySet())

    private data class SendPanel(
        val blocked: Boolean,
        val canBlock: Boolean,
        val attachedImage: Uri?,
        val canSend: Boolean,
        val selection: Set<MessageKey>,
    )

    private val blockingState = combine(blocked, canBlock) { isBlocked, blockingAvailable ->
        isBlocked to blockingAvailable
    }

    private val sendPanel = combine(blockingState, attachedImage, canSend, selectedKeys) {
            (isBlocked, blockingAvailable), attachment, sendAllowed, selection ->
        SendPanel(isBlocked, blockingAvailable, attachment, sendAllowed, selection)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val messages = threadId.filterNotNull()
        .flatMapLatest(messagesRepository::messages)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    // Wait for the thread lookup. A group can have only one sender so far,
    // and a sent MMS may have no sender address at all.
    private val addresses = combine(messages, recipients.filterNotNull()) { rows, participants ->
        participants.ifEmpty { rows.map { it.address }.filter { it.isNotBlank() }.distinct() }
    }.distinctUntilChanged()

    init {
        viewModelScope.launch {
            val single = addresses.map { it.singleOrNull() }.distinctUntilChanged()
            combine(single, refresh) { address, _ -> address }.collectLatest { address ->
                if (contact.value?.address != address) contact.value = null
                if (address != null) {
                    val match = if (isContactNumber(address)) contactsRepository.lookupContact(address) else null
                    contact.value = Lookup(address, match)
                }
                blocked.value = address != null && blockedNumbersRepository.isBlocked(address)
            }
        }
    }

    fun refreshContact() {
        canSend.value = smsRole.isHeld()
        composer?.resume()
        if (threadId.value != null) refreshSims()
        contactsRepository.refresh()
        refresh.update { it + 1 }
    }

    val uiState: StateFlow<ConversationUiState> = combine(
        messages,
        contactsRepository.contacts(),
        contact,
        sendPanel,
        addresses,
    ) { messages, contacts, lookup, panel, addresses ->
        val address = addresses.singleOrNull()
        val resolved = lookup?.takeIf { it.address == address }
        val soloMatch = resolved?.match
        ConversationUiState(
            loading = false,
            messages = messages,
            title = soloMatch?.displayName ?: conversationTitle(addresses, contacts),
            photoUri = soloMatch?.photoUri,
            contactId = soloMatch?.contactId,
            lookupKey = soloMatch?.lookupKey,
            contactPending = address != null && resolved == null,
            address = address,
            isGroup = addresses.size > 1,
            blocked = panel.blocked,
            canBlock = panel.canBlock,
            attachedImageUri = panel.attachedImage?.toString(),
            canSend = panel.canSend,
            selectedMessageKeys = panel.selection.filterTo(mutableSetOf()) { key ->
                messages.any { it.selectionKey == key }
            },
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ConversationUiState(),
    )

    private fun refreshSims() {
        val panel = composer ?: return
        viewModelScope.launch {
            panel.latestSubscription = messages.first().lastOrNull()?.subscriptionId
            panel.sims.refresh(panel.latestSubscription)
        }
    }

    private val unavailable = MutableStateFlow(false)
    internal val keypadUnavailable: StateFlow<Boolean> = unavailable

    fun open(threadId: Long, shared: String? = null, editId: String? = null, fromKeypad: Boolean = false) {
        if (this.threadId.value == threadId) return
        this.threadId.value = threadId
        canSend.value = smsRole.isHeld()
        viewModelScope.launch {
            val members = messagesRepository.recipients(threadId)
            // A keypad request is for one recipient. Never prefill a group or a guessed sender.
            if (fromKeypad && (members.singleOrNull().isNullOrBlank() || !smsRole.isHeld())) {
                unavailable.value = true
                return@launch
            }
            recipients.value = members
            launch { composer?.open(members, shared, editId) }
            messagesRepository.markThreadRead(threadId)
            messageNotifier.cancelThread(threadId)
            canBlock.value = blockedNumbersRepository.canBlock()
        }
    }

    // Called by the screen whenever the visible message list changes, so a
    // message arriving while the user is reading the thread is also marked
    // read and its notification cleared — open() alone only covers entry.
    fun onMessagesViewed() {
        val id = threadId.value ?: return
        viewModelScope.launch {
            messagesRepository.markThreadRead(id)
            messageNotifier.cancelThread(id)
        }
    }

    fun onToggleBlocked() {
        val target = uiState.value.address ?: return
        viewModelScope.launch {
            if (blocked.value) {
                if (blockedNumbersRepository.unblock(target)) blocked.value = false
            } else {
                if (blockedNumbersRepository.block(target)) blocked.value = true
            }
        }
    }

    fun onAttachImage(imageUri: Uri?) {
        if (camera?.attachedUri != imageUri) camera?.removeAttachment()
        attachedImage.value = imageUri
    }

    fun currentAttachment(): Uri? = attachedImage.value

    suspend fun beginCapture(): Uri? = camera?.begin()

    fun captureResult(success: Boolean) {
        viewModelScope.launch {
            camera?.complete(success)?.let { attachedImage.value = it }
        }
    }

    override fun onCleared() {
        camera?.close()
    }

    private var choosing = false

    /** Resolve before clearing the editor or discarding a failed row. The picker may outlive a SIM. */
    private fun withSim(retry: Message? = null, confirmed: Int? = null, send: (Int?) -> Unit) {
        val panel = composer
        if (panel == null) {
            send(retry?.subscriptionId?.takeIf { it >= 0 })
            return
        }
        if (choosing || panel.draft.busy || panel.sims.prompt != null) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            choosing = true
            try {
                val sims = panel.sims
                sims.refresh(uiState.value.messages.lastOrNull()?.subscriptionId)
                if (!canSend.value || panel.draft.busy) return@launch
                val id = sims.resolve(confirmed ?: retry?.subscriptionId ?: sims.selected)
                if (id == null && sims.cards.size > 1) {
                    sims.prompt = { picked ->
                        if (retry == null) sims.choose(picked)
                        withSim(retry, picked, send)
                    }
                } else send(id)
            } finally {
                choosing = false
            }
        }
    }

    fun onSendText(body: String) {
        if (!canSend.value) return
        val state = uiState.value
        val trimmed = body.trim()
        val attachment = attachedImage.value
        if (trimmed.isEmpty() && attachment == null) return
        val group = recipients.value?.takeIf { it.size > 1 }
        val targets = group ?: listOf(state.address ?: return)
        withSim { subscription ->
            // Input remains editable while subscriptions are being read.
            if (attachment != attachedImage.value || (composer != null && composer.draft.value.text != body)) {
                return@withSim
            }
            val picture = camera?.takeForSend()
            attachedImage.value = null
            val send: suspend () -> Unit = {
                var started = false
                try {
                    val result = when {
                        group != null || attachment != null -> {
                            // Without a subscription list keep the previous group reply behaviour.
                            val fallback = if (group == null) null else state.messages.lastOrNull { it.incoming }
                            mmsSender.send(targets, trimmed.ifEmpty { null }, attachment,
                                subscription ?: fallback?.subscriptionId ?: -1)
                        }
                        subscription != null -> smsSender.send(targets.single(), trimmed, subscription)
                        else -> smsSender.send(targets.single(), trimmed)
                    }
                    started = result != null
                } finally {
                    val restore = !started && composer != null && attachedImage.value == null
                    if (picture != null) camera.finishSend(picture, restore)
                    if (restore) attachedImage.value = attachment
                }
                if (composer != null) {
                    if (started) composer.draft.sent() else {
                        composer.draft.failedStart()
                        if (composer.draft.conflict == null) composer.error = R.string.incall_reject_message_failed
                    }
                }
                messagesRepository.refresh()
            }
            if (composer != null) composer.submit(sending = true, action = send) else viewModelScope.launch { send() }
        }
    }

    private val retrying = mutableSetOf<Long>()

    fun onRetry(message: Message) {
        if (!canSend.value || message.isMms || message.incoming || message.status != MessageStatus.FAILED) return
        val body = message.body ?: return
        if (composer?.schedules?.any { it.providerId == message.id } == true) return
        withSim(retry = message) { subscription ->
            // The row may have been deleted, delivered or claimed while the SIM picker was open.
            if (composer != null && (message !in uiState.value.messages ||
                    composer.schedules.any { it.providerId == message.id })) return@withSim
            if (!retrying.add(message.id)) return@withSim
            viewModelScope.launch {
                try {
                    val replacement = if (subscription == null) smsSender.send(message.address, body)
                        else smsSender.send(message.address, body, subscription)
                    if (replacement != null) smsSender.discardFailed(message.id)
                    messagesRepository.refresh()
                } finally {
                    retrying.remove(message.id)
                }
            }
        }
    }

    fun onToggleMessageSelection(message: Message) {
        val key = message.selectionKey
        selectedKeys.value = selectedKeys.value.let { if (key in it) it - key else it + key }
    }

    fun onClearSelection() {
        selectedKeys.value = emptySet()
    }

    fun onDeleteSelected() {
        val targets = selectedKeys.value
        if (targets.isEmpty()) return
        viewModelScope.launch {
            targets.forEach { messagesRepository.deleteMessage(it.id, it.isMms) }
            selectedKeys.value = emptySet()
            messagesRepository.refresh()
        }
    }

    fun onShareSelected(onReady: (Intent) -> Unit) {
        val targets = uiState.value.selectedMessages
        if (targets.isEmpty()) return
        viewModelScope.launch {
            val intent = messageSharer.shareIntent(targets) ?: return@launch
            selectedKeys.value = emptySet()
            onReady(intent)
        }
    }

    private suspend fun deletionRecipients(target: Long): List<String> {
        val members = recipients.value?.takeIf { it.isNotEmpty() } ?: messagesRepository.recipients(target)
        if (members.isNotEmpty()) return members
        // Only a uniform SMS history identifies a peer on its own. An MMS sender
        // may be one member of a group, with a different private conversation.
        val rows = uiState.value.messages
        if (rows.any { it.isMms || it.address.isBlank() }) return emptyList()
        return rows.map { it.address }.distinct().takeIf { it.size == 1 }.orEmpty()
    }

    suspend fun hasSchedulesForDeletion(): Boolean {
        val target = threadId.value ?: return false
        return composer?.hasSchedulesForDeletion { deletionRecipients(target) } == true
    }

    fun onDeleteConversation(onDeleted: () -> Unit) {
        val target = threadId.value ?: return
        if (composer == null) {
            viewModelScope.launch { if (messagesRepository.deleteThread(target)) onDeleted() }
        } else {
            val localOnly = composer.draft.ready && !uiState.value.loading && uiState.value.messages.isEmpty()
            composer.delete(
                recipients = { deletionRecipients(target) },
                deleteThread = { localOnly || messagesRepository.deleteThread(target) },
                done = onDeleted,
            )
        }
    }
}
