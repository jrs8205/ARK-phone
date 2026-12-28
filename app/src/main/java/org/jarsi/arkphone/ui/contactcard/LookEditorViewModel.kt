package org.jarsi.arkphone.ui.contactcard

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.R
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.looks.CallLookRepository
import org.jarsi.arkphone.looks.LoadedLook
import org.jarsi.arkphone.looks.LookPicture

internal data class EditorState(
    val look: LoadedLook = LoadedLook(null, null),
    val busy: Boolean = true,
    val saved: Boolean = false,
    val askToSave: Boolean = false,
    @StringRes val error: Int? = null,
)

/** The draft and its question survive rotation together. Neither goes into saved instance state. */
@HiltViewModel
internal class LookEditorViewModel @Inject constructor(
    private val repository: CallLookRepository,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : ViewModel() {
    private val draft = MutableStateFlow(EditorState())
    val state = draft.asStateFlow()
    private var contact: Long? = null
    private var picture: LookPicture? = null
    private var originalPicture: LookPicture? = null
    private var originalColor: String? = null
    private var task: Job? = null

    fun hasChanges(): Boolean = draft.value.look.color != originalColor ||
        !picture?.jpeg.contentEquals(originalPicture?.jpeg)

    fun showSavePrompt(show: Boolean) {
        if (!draft.value.busy) draft.value = draft.value.copy(askToSave = show)
    }

    fun open(id: Long) {
        if (contact == id) return
        close()
        contact = id
        work {
            val current = repository.forContact(id)
            originalColor = current?.color
            originalPicture = current?.picture
            picture = current?.picture
            val bitmap = withContext(io) { current?.picture?.bitmap() }
            EditorState(LoadedLook(current?.color, bitmap))
        }
    }

    fun close() {
        task?.cancel()
        contact = null
        originalPicture = null
        originalColor = null
        picture = null
        draft.value = EditorState()
    }

    private fun work(@StringRes error: Int = R.string.look_error, body: suspend () -> EditorState?) {
        val before = draft.value.copy(askToSave = false)
        draft.value = before.copy(busy = true, error = null)
        task = viewModelScope.launch {
            val next = try {
                body()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            draft.value = (next ?: before.copy(error = error)).copy(busy = false)
        }
    }

    fun pick(resolver: ContentResolver, uri: Uri) {
        if (draft.value.busy) return
        work(R.string.look_invalid_picture) {
            val copy = repository.draft(resolver, uri) ?: return@work null
            val image = withContext(io) { copy.bitmap() } ?: return@work null
            picture = copy
            EditorState(LoadedLook(draft.value.look.color, image))
        }
    }

    fun pickerUnavailable() {
        draft.value = draft.value.copy(error = R.string.look_invalid_picture)
    }

    fun colour(id: String) {
        if (!draft.value.busy) draft.value = draft.value.copy(look = draft.value.look.copy(color = id), error = null)
    }

    fun removePicture() {
        if (draft.value.busy) return
        picture = null
        draft.value = EditorState(LoadedLook(draft.value.look.color, null), busy = false)
    }

    fun defaultLook() {
        if (draft.value.busy) return
        picture = null
        draft.value = EditorState(busy = false)
    }

    fun save() {
        val id = contact ?: return
        if (draft.value.busy) return
        work {
            val color = draft.value.look.color
            val ok = if (picture == null && color == null) repository.reset(id)
                else repository.save(id, color, picture)
            if (ok) EditorState(saved = true) else null
        }
    }
}
