package org.jarsi.arkphone.ui.messages

import android.Manifest
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jarsi.arkphone.data.ContactsRepository
import org.jarsi.arkphone.data.MessageOutbox
import org.jarsi.arkphone.data.MessagesRepository
import org.jarsi.arkphone.data.model.Contact
import org.jarsi.arkphone.data.model.Conversation
import org.jarsi.arkphone.messaging.MessageNotifier
import org.jarsi.arkphone.messaging.ScheduleEngine
import org.jarsi.arkphone.messaging.SmsRole
import org.jarsi.arkphone.util.PermissionChecker
import org.jarsi.arkphone.util.sameCaller

/** One conversation row with its display identity resolved from contacts. */
data class ConversationItem(
    val conversation: Conversation,
    val title: String,
    val photoUri: String?,
    val isGroup: Boolean,
    val recipientKey: String = "",
    val hasDraft: Boolean = false,
    val hasSchedules: Boolean = false,
)

data class MessagesUiState(
    val loading: Boolean = true,
    val conversations: List<ConversationItem> = emptyList(),
    val query: String = "",
    val hasReadSmsPermission: Boolean = true,
    val isDefaultSmsApp: Boolean = true,
    val selectedThreadIds: Set<Long> = emptySet(),
) {
    val selectionActive: Boolean get() = selectedThreadIds.isNotEmpty()
}

/** Contact names for every participant, the raw address when unknown. */
internal fun conversationTitle(addresses: List<String>, contacts: List<Contact>): String =
    addresses.joinToString(", ") { address ->
        contacts.firstOrNull { it.phoneNumber != null && sameCaller(it.phoneNumber, address) }
            ?.displayName ?: address
    }

internal fun matchesConversationQuery(item: ConversationItem, query: String): Boolean {
    if (query.isBlank()) return true
    if (item.hasDraft && item.conversation.snippet?.contains(query, ignoreCase = true) == true) return true
    if (item.title.contains(query, ignoreCase = true)) return true
    val queryDigits = query.filter { it.isDigit() }
    if (queryDigits.isEmpty()) return false
    return item.conversation.addresses.any { address ->
        val numberDigits = address.filter { it.isDigit() }
        // "0445..." must also find "+358 44 5..." — retry without the trunk
        // zero, but never with the empty rest of a lone "0".
        numberDigits.contains(queryDigits) ||
            (
                queryDigits.length > 1 && queryDigits.startsWith("0") &&
                    numberDigits.contains(queryDigits.drop(1))
                )
    }
}

private fun singleContactPhoto(addresses: List<String>, contacts: List<Contact>): String? {
    val address = addresses.singleOrNull() ?: return null
    return contacts.firstOrNull { it.phoneNumber != null && sameCaller(it.phoneNumber, address) }
        ?.photoUri
}

@HiltViewModel
class MessagesViewModel @Inject constructor(
    private val repository: MessagesRepository,
    contactsRepository: ContactsRepository,
    private val permissionChecker: PermissionChecker,
    private val smsRole: SmsRole,
    private val messageNotifier: MessageNotifier,
    private val outbox: MessageOutbox? = null,
    private val engine: ScheduleEngine? = null,
) : ViewModel() {

    private val permissionState = MutableStateFlow(hasSmsPermission())
    private val roleState = MutableStateFlow(smsRole.isHeld())
    private val query = MutableStateFlow("")
    private val selected = MutableStateFlow<Set<Long>>(emptySet())
    private val deletionError = MutableStateFlow(false)
    val deleteFailed: StateFlow<Boolean> = deletionError

    fun dismissDeleteFailure() {
        deletionError.value = false
    }

    private val access = combine(permissionState, roleState, selected) { hasPermission, roleHeld, sel ->
        Triple(hasPermission, roleHeld, sel)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val bodyMatchedThreadIds: Flow<Set<Long>> =
        query.mapLatest { repository.threadIdsMatchingBody(it) }

    private val merger = ConversationMerger()
    private val rows = if (outbox == null) {
        repository.conversations().map { list ->
            list.map { ConversationItem(it, "", null, it.addresses.size > 1) }
        }
    } else {
        combine(repository.conversations(), outbox.dao.drafts(), outbox.dao.schedules()) { threads, drafts, scheduled ->
            merger.merge(threads, drafts, scheduled, outbox.region.countryIso())
        }.flowOn(outbox.io)
    }

    val uiState: StateFlow<MessagesUiState> = combine(
        rows,
        contactsRepository.contacts(),
        query,
        access,
        bodyMatchedThreadIds,
    ) { conversations, contacts, query, (hasPermission, roleHeld, sel), bodyMatches ->
        val items = conversations.map { item ->
            val conversation = item.conversation
            item.copy(
                title = conversationTitle(conversation.addresses, contacts),
                photoUri = singleContactPhoto(conversation.addresses, contacts),
                isGroup = conversation.addresses.size > 1,
            )
        }
        MessagesUiState(
            loading = false,
            conversations = items.filter {
                matchesConversationQuery(it, query) || it.conversation.threadId in bodyMatches
            },
            query = query,
            hasReadSmsPermission = hasPermission,
            isDefaultSmsApp = roleHeld,
            selectedThreadIds = sel.filterTo(mutableSetOf()) { id ->
                conversations.any { it.conversation.threadId == id }
            },
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MessagesUiState(
            loading = true,
            hasReadSmsPermission = hasSmsPermission(),
            isDefaultSmsApp = smsRole.isHeld(),
        ),
    )

    fun onQueryChange(value: String) {
        query.value = value
    }

    fun onToggleSelection(threadId: Long) {
        selected.value = selected.value.let { if (threadId in it) it - threadId else it + threadId }
    }

    /** Selects every visible conversation, or clears the selection when
     *  everything is already selected so the icon works as a toggle. */
    fun onSelectAll() {
        val visible = uiState.value.conversations.mapTo(mutableSetOf()) {
            it.conversation.threadId
        }
        selected.value = if (selected.value.containsAll(visible)) emptySet() else visible
    }

    fun onClearSelection() {
        selected.value = emptySet()
    }

    fun onDeleteSelected() {
        val targets = uiState.value.conversations.filter { it.conversation.threadId in selected.value }
        if (targets.isEmpty()) return
        (outbox?.scope ?: viewModelScope).launch {
            var failed = false
            targets.forEach { item ->
                val id = item.conversation.threadId
                // The conversation screen was never opened, so nothing else
                // ever cancels a deleted thread's notification. A failed
                // delete keeps it: the unread messages still exist.
                val deleted = try {
                    engine?.delete(item.recipientKey) {
                        id < 0 || repository.deleteThread(id)
                    } ?: repository.deleteThread(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!deleted) failed = true
                if (deleted && id >= 0) messageNotifier.cancelThread(id)
            }
            if (failed) deletionError.value = true
            selected.value = emptySet()
            repository.refresh()
        }
    }

    fun refreshPermissionState() {
        permissionState.value = hasSmsPermission()
        roleState.value = smsRole.isHeld()
        repository.refresh()
    }

    private fun hasSmsPermission() = permissionChecker.has(Manifest.permission.READ_SMS)
}
