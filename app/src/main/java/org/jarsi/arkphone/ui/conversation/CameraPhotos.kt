package org.jarsi.arkphone.ui.conversation

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.messaging.MmsFileProvider

internal object CapturePhoto : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent =
        super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri("", input)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
}

/** The only files we own are captures created here. Never infer ownership from an incoming URI. */
class CameraPhotos internal constructor(
    private val directory: File,
    private val saved: SavedStateHandle,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val uriForFile: (File) -> Uri,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        saved: SavedStateHandle,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher io: CoroutineDispatcher,
    ) : this(File(context.cacheDir, "mms/camera"), saved, scope, io, { file ->
        FileProvider.getUriForFile(context, MmsFileProvider.AUTHORITY, file)
    })

    private companion object {
        const val PENDING = "camera.pending"
        const val ATTACHED = "camera.attached"
        const val DAY = 86_400_000L
        val names = Regex("capture-[a-f0-9-]{36}[.]jpg")
        // A sweep in a second window must also spare a send continuing after its window closed.
        val active = ConcurrentHashMap.newKeySet<String>()
    }

    private var preparing = false
    private var closed = false
    private fun name(key: String) = saved.get<String>(key)?.takeIf(names::matches)
    private fun uri(name: String) = uriForFile(File(directory, name))

    val attachedUri: Uri? get() = name(ATTACHED)?.let(::uri)

    init {
        listOfNotNull(name(PENDING), name(ATTACHED)).forEach(active::add)
        scope.launch(io) {
            val cutoff = System.currentTimeMillis() - DAY
            directory.listFiles()?.forEach { file ->
                if (names.matches(file.name) && file.lastModified() < cutoff && file.name !in active) file.delete()
            }
        }
    }

    private fun discard(name: String) {
        active.remove(name)
        scope.launch(io) { File(directory, name).delete() }
    }

    suspend fun begin(): Uri? {
        if (closed || preparing || name(PENDING) != null) return null
        val next = "capture-${UUID.randomUUID()}.jpg"
        active.add(next)
        preparing = true
        try {
            val output = withContext(io) {
                directory.mkdirs()
                check(File(directory, next).createNewFile())
                uri(next)
            }
            if (!closed) {
                saved[PENDING] = next
                return output
            }
        } catch (e: CancellationException) {
            discard(next)
            throw e
        } catch (_: Exception) {
            // A full cache or unavailable provider must not replace an existing attachment.
        } finally {
            preparing = false
        }
        discard(next)
        return null
    }

    suspend fun complete(success: Boolean): Uri? {
        val pending = name(PENDING) ?: return null
        val usable = success && withContext(io) { File(directory, pending).length() > 0 }
        if (closed || name(PENDING) != pending) return null
        saved.remove<String>(PENDING)
        if (!usable) {
            discard(pending)
            return null
        }
        removeAttachment()
        saved[ATTACHED] = pending
        return uri(pending)
    }

    fun removeAttachment() {
        takeForSend()?.let(::discard)
    }

    fun takeForSend(): String? = name(ATTACHED)?.also { saved.remove<String>(ATTACHED) }

    fun finishSend(name: String, restore: Boolean) {
        if (!closed && restore) saved[ATTACHED] = name else discard(name)
    }

    fun close() {
        closed = true
        name(PENDING)?.let(::discard)
        saved.remove<String>(PENDING)
        removeAttachment()
    }
}
