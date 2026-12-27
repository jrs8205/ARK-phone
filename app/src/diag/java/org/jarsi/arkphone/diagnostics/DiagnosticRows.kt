package org.jarsi.arkphone.diagnostics

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jarsi.arkphone.R

class ArchiveProvider : FileProvider()

private enum class Marker {
    NO_ARK_RING, CARRIER, STUCK_RING, SILENT_RING, NO_VIBRATION, NO_AUDIO, DROPPED, CRASH_FREEZE, OTHER
}

private val exports = Mutex()

private fun Context.removeArchive(): File {
    val directory = File(cacheDir, "diag-share")
    directory.listFiles()?.forEach { check(it.delete()) }
    return directory
}

private fun Context.shareIntent(sink: EventWriter): Intent {
    val snapshot = sink.submit { snapshot() }
    check(snapshot.isNotEmpty())
    val tmp = File.createTempFile("events", ".tmp", cacheDir)
    try {
        writeArchive(snapshot, tmp)
        val directory = removeArchive()
        check(directory.isDirectory || directory.mkdir())
        // Never reuse a URI that may still have a temporary grant.
        val archive = File(directory, "ark-" + UUID.randomUUID() + ".zip")
        check(tmp.renameTo(archive))
        val uri = FileProvider.getUriForFile(this, "$packageName.diag.share", archive)
        return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, null)
    } finally {
        tmp.delete()
    }
}

@Composable
internal fun DiagnosticRows() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var picker by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    fun perform(task: suspend (EventWriter) -> Unit) {
        busy = true
        scope.launch {
            try {
                task(checkNotNull(writer))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, R.string.diag_error, Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }
    TextButton(onClick = { picker = true }, enabled = !busy) { Text(stringResource(R.string.diag_mark)) }
    TextButton(enabled = !busy, onClick = {
        perform { sink ->
            context.startActivity(withContext(Dispatchers.IO) { exports.withLock { context.shareIntent(sink) } })
        }
    }) { Text(stringResource(R.string.diag_share)) }
    TextButton(onClick = { confirm = true }, enabled = !busy) { Text(stringResource(R.string.diag_clear)) }
    val labels = stringArrayResource(R.array.diag_categories)
    if (picker) AlertDialog(
        onDismissRequest = { picker = false },
        title = { Text(stringResource(R.string.diag_mark)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp)) {
                items(Marker.entries.size) { i ->
                    TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
                        picker = false
                        perform { sink ->
                            val number = withContext(Dispatchers.IO) {
                                sink.mark { next ->
                                    Entry(E.log_marker).apply {
                                        num(K.marker, next)
                                        choice(K.category, Marker.entries[i])
                                    }.encode()
                                }
                            }
                            Toast.makeText(context, resources.getString(R.string.diag_number, number), Toast.LENGTH_LONG).show()
                        }
                    }) { Text(labels[i]) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { picker = false }) { Text(stringResource(R.string.diag_cancel)) }
        },
    )
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.diag_question)) },
        dismissButton = {
            TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.diag_cancel)) }
        },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                perform { sink ->
                    withContext(Dispatchers.IO) {
                        exports.withLock {
                            sink.clearLog()
                            context.removeArchive()
                        }
                    }
                    Toast.makeText(context, R.string.diag_cleared, Toast.LENGTH_SHORT).show()
                }
            }) { Text(stringResource(R.string.diag_clear)) }
        },
    )
}
