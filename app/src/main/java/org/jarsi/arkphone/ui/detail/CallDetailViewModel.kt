package org.jarsi.arkphone.ui.detail

import android.telephony.PhoneNumberUtils
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jarsi.arkphone.data.BlockedNumbersRepository
import org.jarsi.arkphone.data.CallLogRepository
import org.jarsi.arkphone.data.ContactsRepository
import org.jarsi.arkphone.data.SimAccountRepository
import org.jarsi.arkphone.data.WhatsAppCallLogRepository
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.data.model.CallType
import org.jarsi.arkphone.data.model.ContactAppAction
import org.jarsi.arkphone.data.model.ContactMatch
import org.jarsi.arkphone.data.model.SimAccount
import org.jarsi.arkphone.telecom.detailAppActions

data class CallStats(
    val total: Int,
    val incoming: Int,
    val outgoing: Int,
    val missed: Int,
    val totalDurationSeconds: Long,
    val latestMillis: Long?,
)

fun computeCallStats(entries: List<CallLogEntry>): CallStats = CallStats(
    total = entries.size,
    incoming = entries.count { it.type == CallType.INCOMING },
    outgoing = entries.count { it.type == CallType.OUTGOING },
    missed = entries.count { it.type == CallType.MISSED },
    totalDurationSeconds = entries.sumOf { it.durationSeconds },
    latestMillis = entries.maxOfOrNull { it.timestampMillis },
)

data class CallDetailUiState(
    val number: String = "",
    val displayName: String? = null,
    val contact: ContactMatch? = null,
    val contactPending: Boolean = false,
    val appActions: List<ContactAppAction> = emptyList(),
    val photoUri: String? = null,
    val blocked: Boolean = false,
    val canBlock: Boolean = false,
    val entries: List<CallLogEntry> = emptyList(),
    val loading: Boolean = true,
    val simAccounts: List<SimAccount> = emptyList(),
) {
    val stats: CallStats get() = computeCallStats(entries)
    val hasWhatsAppCalls: Boolean get() = entries.any { it.source == CallSource.WHATSAPP }
    internal val actions = detailAppActions(appActions, number)

    /** False for a name-only WhatsApp caller — phone actions are hidden then. */
    val hasNumber: Boolean get() = number.isNotBlank()
}

@HiltViewModel
class CallDetailViewModel @Inject constructor(
    private val callLogRepository: CallLogRepository,
    private val contactsRepository: ContactsRepository,
    private val blockedNumbersRepository: BlockedNumbersRepository,
    private val whatsAppCallLogRepository: WhatsAppCallLogRepository,
    private val simAccountRepository: SimAccountRepository,
) : ViewModel() {

    private val simAccounts = MutableStateFlow<List<SimAccount>>(emptyList())

    init {
        viewModelScope.launch { simAccounts.value = simAccountRepository.accounts() }
    }

    /** What the detail view is about: a phone number, or — for WhatsApp
     *  callers whose number could not be safely resolved — a bare name.
     *  A name key never coalesces with numbered rows: those belong to the
     *  number's own detail view. */
    private sealed interface DetailKey
    private data class NumberKey(val number: String) : DetailKey
    private data class NameKey(val name: String) : DetailKey

    private val key = MutableStateFlow<DetailKey?>(null)
    private data class ContactState(
        val match: ContactMatch? = null,
        val actions: List<ContactAppAction> = emptyList(),
        val pending: Boolean = false,
        val number: String? = null,
    )

    private val contact = MutableStateFlow(ContactState())
    private var contactJob: Job? = null
    private var blockJob: Job? = null
    private val blocked = MutableStateFlow(false)
    private val canBlock = MutableStateFlow(false)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val entries = key.filterNotNull().flatMapLatest { target ->
        callLogRepository.callLog().map { all ->
            when (target) {
                is NumberKey -> all.filter { PhoneNumberUtils.compare(it.number, target.number) }
                is NameKey -> all.filter {
                    it.source == CallSource.WHATSAPP && it.number.isBlank() &&
                        it.displayName == target.name
                }
            }
        }
    }

    private val blockingState = combine(blocked, canBlock, simAccounts) { isBlocked, available, sims ->
        Triple(isBlocked, available, sims)
    }

    val uiState: StateFlow<CallDetailUiState> = combine(
        key.filterNotNull(), entries, contact, blockingState,
    ) { target, matching, result, (isBlocked, blockingAvailable, sims) ->
        val number = (target as? NumberKey)?.number.orEmpty()
        val current = result.takeIf { it.number == number } ?: ContactState(pending = number.isNotBlank())
        val match = current.match
        CallDetailUiState(
            number = number,
            contact = match,
            contactPending = current.pending,
            appActions = current.actions,
            displayName = when (target) {
                is NameKey -> target.name
                is NumberKey -> match?.displayName?.takeIf { it.isNotBlank() }
                    ?: matching.firstOrNull { it.displayName != null }?.displayName
            },
            photoUri = match?.photoUri,
            blocked = isBlocked,
            canBlock = blockingAvailable,
            entries = matching,
            loading = false,
            simAccounts = sims,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = CallDetailUiState(),
    )

    fun setNumber(target: String) {
        if (key.value == NumberKey(target)) {
            refreshContact()
            return
        }
        key.value = NumberKey(target)
        refreshContact()
        blockJob?.cancel()
        blockJob = viewModelScope.launch {
            canBlock.value = blockedNumbersRepository.canBlock()
            blocked.value = blockedNumbersRepository.isBlocked(target)
        }
    }

    fun refreshContact() {
        contactJob?.cancel()
        val number = (key.value as? NumberKey)?.number
        if (number.isNullOrBlank()) {
            contact.value = ContactState()
            return
        }
        if (contact.value.number != number || contact.value.match == null) {
            contact.value = ContactState(pending = true, number = number)
        }
        contactJob = viewModelScope.launch {
            val match = contactsRepository.lookupContact(number)
            val details = match?.contactId?.let { contactsRepository.contactDetails(it) }
            ensureActive()
            contact.value = ContactState(match, details?.appActions.orEmpty(), number = number)
        }
    }

    fun setNameKey(name: String) {
        if (key.value == NameKey(name)) return
        key.value = NameKey(name)
        refreshContact()
        blockJob?.cancel()
        blocked.value = false
        canBlock.value = false
    }

    fun onToggleBlocked() {
        val target = (key.value as? NumberKey)?.number ?: return
        viewModelScope.launch {
            if (blocked.value) {
                if (blockedNumbersRepository.unblock(target)) blocked.value = false
            } else {
                if (blockedNumbersRepository.block(target)) blocked.value = true
            }
        }
    }

    fun onDeleteHistory() {
        when (val target = key.value) {
            is NumberKey -> viewModelScope.launch { callLogRepository.deleteCallsFor(target.number) }
            is NameKey -> viewModelScope.launch {
                whatsAppCallLogRepository.deleteCallsForName(target.name)
            }
            null -> Unit
        }
    }
}
