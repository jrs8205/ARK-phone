package org.jarsi.arkphone.ui.incall

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.CallLogRepository
import org.jarsi.arkphone.data.SimAccountRepository
import org.jarsi.arkphone.data.model.SimAccount
import org.jarsi.arkphone.data.simLabelFor
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.looks.CallLookRepository
import org.jarsi.arkphone.looks.CallerMatch
import org.jarsi.arkphone.looks.LoadedLook
import org.jarsi.arkphone.looks.LookContact
import org.jarsi.arkphone.looks.usableNumber
import org.jarsi.arkphone.telecom.CallController
import org.jarsi.arkphone.telecom.CallInfo
import org.jarsi.arkphone.telecom.CallStatus
import org.jarsi.arkphone.telecom.RejectMessageSender
import org.jarsi.arkphone.telecom.RingSilencer
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.util.Toaster
import org.jarsi.arkphone.util.formatDuration
import org.jarsi.arkphone.util.sameCaller
import javax.inject.Inject

data class InCallUiState(
    val call: CallInfo? = null,
    val look: LoadedLook? = null,
    val muted: Boolean = false,
    val speakerOn: Boolean = false,
    val elapsed: String? = null,
    val showKeypad: Boolean = false,
    val dtmfDigits: String = "",
    val callerPhotoUri: String? = null,
    val knownCaller: Boolean = true,
    val lastCalledMillis: Long? = null,
    val callerContactId: Long? = null,
    val callerDisplayName: String? = null,
    /** SIM the call uses; null when the device has only one. */
    val simLabel: String? = null,
)

@Stable
interface InCallActions {
    fun onAnswer()
    fun onReject()
    fun onHangUp()
    fun onToggleMute()
    fun onToggleSpeaker()
    fun onToggleHold()
    fun onToggleKeypad()
    fun onDtmf(digit: Char)
    fun onSilence()
    fun onRejectWithMessage(message: String)
}

@HiltViewModel
class InCallViewModel internal constructor(
    private val callController: CallController,
    private val identify: suspend (List<String>) -> CallerMatch?,
    private val callLogRepository: CallLogRepository,
    private val simAccountRepository: SimAccountRepository,
    private val clock: Clock,
    private val ringSilencer: RingSilencer,
    private val rejectMessageSender: RejectMessageSender,
    private val toaster: Toaster,
    private val io: CoroutineDispatcher,
) : ViewModel(), InCallActions {

    @Inject constructor(
        controller: CallController,
        looks: CallLookRepository,
        history: CallLogRepository,
        sims: SimAccountRepository,
        clock: Clock,
        silencer: RingSilencer,
        sender: RejectMessageSender,
        toaster: Toaster,
        @IoDispatcher io: CoroutineDispatcher,
    ) : this(controller, looks::identify, history, sims, clock, silencer, sender, toaster, io)

    private val keypadVisible = MutableStateFlow(false)

    private val ticker = flow {
        while (true) {
            emit(clock.nowMillis())
            delay(1_000)
        }
    }

    private data class Target(val id: String, val number: String?, val identity: List<String>)
    private fun CallInfo.target(): Target {
        val visible = number?.takeIf { (canIdentify || viaArkCall) && usableNumber(it) }
        val identity = if (canIdentify && visible != null) linkedNumbers.ifEmpty { listOf(visible) } else emptyList()
        return Target(id, visible, identity)
    }

    private data class CallerContext(
        val target: Target? = null,
        val contact: LookContact? = null,
        val known: Boolean = true,
        val lastCalledMillis: Long? = null,
        val look: LoadedLook? = null,
    )

    private val simAccounts = MutableStateFlow<List<SimAccount>>(emptyList())
    private val details = MutableStateFlow(CallerContext())

    init {
        viewModelScope.launch { simAccounts.value = simAccountRepository.accounts() }
        viewModelScope.launch {
            var pending: Job? = null
            callController.calls.map { primaryCall(it)?.target() }.distinctUntilChanged().collect { target ->
                pending?.cancel()
                if (target == null) return@collect // Keep the ended screen during its closing grace.
                details.value = CallerContext(target)
                val number = target.number ?: return@collect
                // Don't join an old provider query before starting the next one.
                pending = launch {
                    launch {
                        val last = optional {
                            withContext(io) {
                                callLogRepository.callLog().first()
                                    .firstOrNull { sameCaller(it.number, number) }?.timestampMillis
                            }
                        }
                        details.update { if (it.target == target) it.copy(lastCalledMillis = last) else it }
                    }
                    if (target.identity.isEmpty()) return@launch
                    val start = traceTime()
                    val match = optional { identify(target.identity) }
                    if (DIAG) record(E.call_contact) { localId(target.id); since(start); flag(K.matched, match != null) }
                    details.update {
                        if (it.target == target) it.copy(contact = match?.contact, known = match != null) else it
                    }
                    if (match != null) {
                        val found = traceTime()
                        val look = optional { match.loadLook() }
                        if (DIAG) record(E.call_look) { localId(target.id); since(found); flag(K.matched, look != null) }
                        details.update { if (it.target == target) it.copy(look = look) else it }
                    }
                }
            }
        }
    }

    private suspend fun <T> optional(query: suspend () -> T?): T? = try {
        query()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    // Telecom removes the call before the screen's closing grace ends; keep
    // the last known caller so the name doesn't flash to "unknown" at hangup.
    private var lastShownCall: CallInfo? = null

    val uiState: StateFlow<InCallUiState> = combine(
        // Nested pair to stay within combine's five-flow limit; endedCall
        // carries the disconnect error of a call Telecom already removed —
        // the list snapshot with the cause can conflate away before the UI
        // collects it.
        combine(callController.calls, callController.endedCall, ::Pair),
        callController.audio, combine(keypadVisible, callController.dtmfDigits, ::Pair), ticker, combine(details, simAccounts, ::Pair),
    ) { (calls, ended), audio, (keypad, digits), now, (loaded, sims) ->
        val live = primaryCall(calls)
        if (live != null) lastShownCall = live
        val call = live ?: ended ?: lastShownCall?.copy(status = CallStatus.DISCONNECTED)
        val caller = loaded.takeIf { it.target == call?.target() } ?: CallerContext()
        InCallUiState(
            call = call,
            look = caller.look,
            muted = audio.muted,
            speakerOn = audio.speakerOn,
            elapsed = call?.connectedAtMillis?.let { formatDuration((now - it) / 1_000) },
            showKeypad = keypad,
            dtmfDigits = digits[live?.id].orEmpty(),
            callerPhotoUri = caller.contact?.photoUri,
            knownCaller = caller.known,
            lastCalledMillis = caller.lastCalledMillis,
            callerContactId = caller.contact?.id,
            callerDisplayName = caller.contact?.name?.takeIf { it.isNotBlank() },
            simLabel = simLabelFor(call?.simAccountId, sims),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(1_000, replayExpirationMillis = 0),
        initialValue = InCallUiState(),
    )

    private fun primaryCall(calls: List<CallInfo>): CallInfo? =
        calls.firstOrNull { it.status != CallStatus.DISCONNECTED } ?: calls.lastOrNull()

    private val primaryId: String?
        get() = uiState.value.call?.id

    override fun onAnswer() { primaryId?.let(callController::answer) }
    override fun onReject() { primaryId?.let(callController::reject) }
    override fun onHangUp() { primaryId?.let(callController::hangUp) }
    override fun onToggleMute() = callController.toggleMute()
    override fun onToggleSpeaker() = callController.toggleSpeaker()
    override fun onToggleHold() { primaryId?.let(callController::toggleHold) }
    override fun onToggleKeypad() { keypadVisible.value = !keypadVisible.value }
    override fun onDtmf(digit: Char) { primaryId?.let { callController.playDtmf(it, digit) } }
    override fun onSilence() {
        val id = primaryId ?: return
        val call = callController.calls.value.firstOrNull { it.id == id && it.status == CallStatus.RINGING } ?: return
        ringSilencer.silenceRinging(call)
    }

    override fun onRejectWithMessage(message: String) {
        val call = uiState.value.call ?: return
        // The rejection happens regardless — the user asked for it — but a
        // failed send (missing SEND_SMS, radio error) must not stay silent.
        val sent =
            (call.canIdentify || call.viaArkCall) &&
                call.number?.let { rejectMessageSender.send(it, message, call.simAccountId) } == true
        if (!sent) toaster.show(R.string.incall_reject_message_failed)
        callController.reject(call.id)
    }
}
