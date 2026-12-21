package org.jarsi.arkphone.ui.conversation

import androidx.compose.runtime.*
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.MessageOutbox
import org.jarsi.arkphone.data.ScheduleState
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.SimRepository
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.messaging.ScheduleDevice
import org.jarsi.arkphone.messaging.ScheduleEngine
import org.jarsi.arkphone.messaging.defaultMessagingSubscriptionId
import org.jarsi.arkphone.messaging.scheduleSim
import org.jarsi.arkphone.util.isContactNumber

/** Activity-scoped through the conversation ViewModel. No Context or URI is saved with a draft. */
class MessageComposer @Inject constructor(
    private val store: MessageOutbox,
    private val engine: ScheduleEngine,
    private val device: ScheduleDevice,
    private val simRepository: SimRepository,
) {
    val draft = DraftEditor(store)
    var schedules by mutableStateOf(emptyList<ScheduledSms>())
        private set
    var exact by mutableStateOf(device.exactAllowed())
        private set
    var editRequest by mutableStateOf<ScheduledSms?>(null)
    var error by mutableStateOf<Int?>(null)
    private var recipient: String? = null
    val eligible get() = isContactNumber(recipient)

    suspend fun open(numbers: List<String>, shared: String?, editId: String?) {
        if (numbers.isEmpty()) return
        recipient = numbers.singleOrNull()
        draft.load(numbers, shared)
        var first = true
        store.dao.schedulesFor(draft.key).collect { rows ->
            schedules = rows
            if (first) editRequest = rows.find { it.id == editId && !it.busy }
            first = false
        }
    }

    fun resume() {
        exact = device.exactAllowed()
        draft.resume()
    }

    suspend fun choices(old: ScheduledSms?): Pair<List<SimCard>, Int?> = withContext(store.io) {
        val active = simRepository.activeSims().filter { it.subscriptionId >= 0 }
        val selected = when {
            old == null -> scheduleSim(active, defaultMessagingSubscriptionId())
            old.installation != device.installation() || old.state == ScheduleState.RESTORED -> null
            else -> old.subscriptionId.takeIf { id -> active.any { it.subscriptionId == id } }
        }
        active to selected
    }

    fun submit(sending: Boolean = false, failure: Int = R.string.schedule_error, action: suspend () -> Unit) {
        if (draft.busy) return
        draft.busy = true
        if (sending) draft.beginSend() else draft.flush()
        store.scope.launch {
            try {
                action()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (sending) {
                    draft.failedStart()
                    error = R.string.incall_reject_message_failed
                } else error = failure
            } finally {
                draft.busy = false
            }
        }
    }

    fun schedule(old: ScheduledSms?, text: String, time: Long, sim: Int, onSaved: () -> Unit) {
        val address = recipient ?: return
        if (!eligible || text.isBlank()) return
        submit {
            val row = old?.copy(body = text.trim(), dueAt = time, subscriptionId = sim)
                ?: ScheduledSms(draft.key, address, text.trim(), time, sim, "", store.clock.nowMillis())
            val saved = if (old == null) engine.save(row, null) { draft.ownsDraft() } else engine.save(row, old)
            if (saved) {
                if (old == null) draft.reset()
                onSaved()
            } else {
                error = R.string.schedule_error
            }
        }
    }

    fun sendNow(row: ScheduledSms, sim: Int? = null) = submit { engine.sendNow(row.id, row.revision, sim) }
    fun cancel(row: ScheduledSms) = submit { engine.cancel(row.id, row.revision) }

    private suspend fun deletionKey(recipients: suspend () -> List<String>): String? {
        if (draft.ready) return draft.key
        val members = recipients()
        if (members.isEmpty()) return null
        return store.locked { store.resolveKey(members) }
    }

    suspend fun hasSchedulesForDeletion(recipients: suspend () -> List<String>): Boolean {
        val key = deletionKey(recipients) ?: return false
        return store.dao.schedulesFor(key).first().isNotEmpty()
    }

    fun delete(
        recipients: suspend () -> List<String>,
        deleteThread: suspend () -> Boolean,
        done: () -> Unit,
    ) = submit(failure = R.string.conversation_delete_failed) {
        // A missing participant list still permits deletion by the provider's thread id.
        val key = deletionKey(recipients)
        val deleted = if (key == null) deleteThread() else engine.delete(key, deleteThread)
        if (deleted) {
            draft.reset()
            done()
        } else error = R.string.conversation_delete_failed
    }
}
