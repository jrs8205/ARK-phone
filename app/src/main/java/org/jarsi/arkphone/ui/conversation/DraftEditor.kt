package org.jarsi.arkphone.ui.conversation

import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.*
import org.jarsi.arkphone.data.MessageDraft
import org.jarsi.arkphone.data.MessageOutbox

data class DraftConflict(val text: String, val unsent: Boolean = false)

/** One editor per conversation. Only the debounce timer is cancellable by the next edit. */
class DraftEditor(private val store: MessageOutbox) {
    var value by mutableStateOf(TextFieldValue())
        private set
    var ready by mutableStateOf(false)
        private set
    var conflict by mutableStateOf<DraftConflict?>(null)
        private set
    var error by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var key by mutableStateOf("")
        private set
    private var addresses = emptyList<String>()
    private var generation = 0L
    private var token: String? = null
    private var dirty = false
    private var editNumber = 0L
    private var editGeneration = 0L
    private var sending: TextFieldValue? = null
    private var sentEdit = 0L
    private var timer: Job? = null

    suspend fun load(numbers: List<String>, shared: String?) {
        if (ready || numbers.isEmpty()) return
        addresses = numbers
        store.locked {
            if (ready) return@locked
            key = store.resolveKey(numbers)
            adopt(store.dao.draft(key))
            ready = true
            if (!shared.isNullOrBlank() && shared != value.text) {
                if (token != null) conflict = DraftConflict(shared) else replace(shared)
            }
        }
    }

    private fun adopt(draft: MessageDraft?) {
        // A send already in flight no longer owns the newly adopted content.
        editNumber++
        token = draft?.token
        generation = store.generation(key)
        val text = draft?.body.orEmpty()
        value = TextFieldValue(text, TextRange(text.length))
        error = false
    }

    /** Another activity for the same thread may have edited, sent or deleted this draft. */
    fun resume() {
        if (!ready || dirty || busy) return
        val before = editNumber
        store.scope.launch {
            store.locked {
                val current = store.dao.draft(key)
                if (!busy && !dirty && before == editNumber && !owns(current)) adopt(current)
            }
        }
    }

    private fun replace(text: String) {
        change(TextFieldValue(text, TextRange(text.length)))
        flush()
    }

    fun chooseAlternative(useAlternative: Boolean) {
        val other = conflict ?: return
        conflict = null
        if (useAlternative) replace(other.text)
    }

    fun change(next: TextFieldValue) {
        if (!ready || conflict != null) return
        val changed = next.text != value.text
        value = next
        if (!changed) return
        editNumber++
        editGeneration = store.generation(key)
        dirty = true
        timer?.cancel()
        if (next.text.isBlank()) flush() else timer = store.scope.launch {
            delay(400)
            enqueue()
        }
    }

    fun flush() {
        timer?.cancel()
        if (dirty) enqueue()
    }

    private fun enqueue() {
        val number = editNumber
        val editedAt = editGeneration
        val body = value.text
        val edit = MessageDraft(key, addresses, body, store.clock.nowMillis())
        dirty = false
        store.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                store.locked {
                    val current = store.dao.draft(key)
                    // A fresh edit after a clear can start a new draft. An older queued edit
                    // or a conflicting replacement must yield to the other window instead.
                    if (editedAt != store.generation(key) || (current != null && !owns(current))) {
                        if (number == editNumber) adopt(current)
                        return@locked
                    }
                    if (body.isBlank()) {
                        store.dao.clearDraft(key)
                        if (number == editNumber) store.cleared(key)
                    } else store.dao.save(edit)
                    generation = store.generation(key)
                    token = edit.token.takeUnless { body.isBlank() }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (number == editNumber) {
                    dirty = true
                    error = true
                }
            }
        }
    }

    private fun owns(row: MessageDraft?) = store.generation(key) == generation && row?.token == token

    /** Called under the outbox lock, including from the schedule transaction. */
    suspend fun ownsDraft() = owns(store.dao.draft(key))

    /** Leave the outgoing text in Room until the sender accepts it. The field stays focused. */
    fun beginSend() {
        sending = value
        sentEdit = editNumber
        flush()
        if (sentEdit == editNumber) value = TextFieldValue()
    }

    fun failedStart() {
        val original = sending ?: return
        sending = null
        if (sentEdit == editNumber) value = original
        else if (original.text.isNotBlank() && original.text != value.text) {
            flush()
            conflict = DraftConflict(original.text, unsent = true)
        }
    }

    suspend fun sent() {
        val submitted = if (sending == null) editNumber else sentEdit
        sending = null
        if (submitted != editNumber) {
            flush()
            return
        }
        store.locked {
            val current = store.dao.draft(key)
            if (submitted != editNumber) return@locked
            if (owns(current)) {
                store.dao.clearDraft(key)
                token = null
                if (submitted == editNumber) {
                    store.cleared(key)
                    reset()
                }
            } else adopt(current)
        }
    }

    fun reset() {
        generation = store.generation(key)
        timer?.cancel()
        dirty = false
        value = TextFieldValue()
        token = null
    }
}
