package org.jarsi.arkphone.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.IOException
import kotlinx.coroutines.launch
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.MessageTemplate
import org.jarsi.arkphone.data.MessageTemplateRepository
import org.jarsi.arkphone.ui.components.MessageTemplateCard
import org.jarsi.arkphone.ui.components.previewText

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageTemplatesScreen(repository: MessageTemplateRepository, onBack: () -> Unit) {
    val rows by repository.templates.collectAsStateWithLifecycle(initialValue = null)
    // An empty id is a new row. Keep only the edited row across recreation.
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun edit(row: MessageTemplate?) {
        editing = row?.id.orEmpty()
        name = row?.name.orEmpty()
        body = row?.text.orEmpty()
        error = false
        deleting = false
    }
    fun commit() {
        val id = editing ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                val ok = if (deleting) repository.delete(id)
                    else repository.save(id.ifEmpty { null }, name, body)
                if (ok) editing = null
                error = !ok
            } catch (_: IOException) {
                error = true
            } finally {
                deleting = false
                busy = false
            }
        }
    }

    val id = editing
    fun back() {
        if (id == null) onBack() else if (!busy) editing = null
    }
    BackHandler(enabled = id != null) { back() }
    Scaffold(topBar = {
        TopAppBar(title = {
            Text(stringResource(when (id) {
                null -> R.string.message_templates
                "" -> R.string.template_add
                else -> R.string.template_edit
            }), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }, navigationIcon = {
            IconButton(onClick = ::back, enabled = !busy) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.settings_back))
            }
        })
    }) { padding ->
        if (id != null) {
            Column(Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState())
                .padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TemplateField(name, R.string.template_name, MessageTemplate.MAX_NAME, true, busy) { name = it }
                TemplateField(body, R.string.template_text, MessageTemplate.MAX_TEXT, false, busy) { body = it }
                if (error) Text(stringResource(R.string.template_error), color = MaterialTheme.colorScheme.error)
                Button(onClick = ::commit, enabled = !busy && MessageTemplate.valid(name, body),
                    modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.template_save)) }
                if (id.isNotEmpty()) {
                    TextButton(onClick = { deleting = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            return@Scaffold
        }
        val list = rows ?: return@Scaffold
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (list.isEmpty()) item {
                Text(stringResource(R.string.template_help), Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
            }
            item {
                if (list.size < MessageTemplate.MAX_COUNT) {
                    Button(onClick = { edit(null) }, modifier = Modifier.padding(horizontal = 20.dp)) {
                        Text(stringResource(R.string.template_add))
                    }
                } else {
                    Text(stringResource(R.string.template_limit, MessageTemplate.MAX_COUNT),
                        Modifier.padding(horizontal = 24.dp))
                }
            }
            items(list, key = { it.id }) { row ->
                MessageTemplateCard(row.title, row.previewText,
                    trailing = { Icon(Icons.Filled.Edit, stringResource(R.string.schedule_edit)) }) { edit(row) }
            }
        }
    }

    if (deleting && id != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) deleting = false },
            title = { Text(stringResource(R.string.template_delete)) },
            text = { Text(MessageTemplate(id, name, body).title, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(onClick = ::commit, enabled = !busy) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = false }, enabled = !busy) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@Composable
private fun TemplateField(value: String, label: Int, limit: Int, single: Boolean, busy: Boolean, change: (String) -> Unit) {
    val length = value.codePointCount(0, value.length)
    OutlinedTextField(
        value = value, onValueChange = change, enabled = !busy,
        label = { Text(stringResource(label)) },
        singleLine = single, minLines = if (single) 1 else 3, maxLines = if (single) 1 else 6,
        keyboardOptions = KeyboardOptions(capitalization = if (single) KeyboardCapitalization.Words
            else KeyboardCapitalization.Sentences),
        isError = length > limit,
        modifier = Modifier.fillMaxWidth().testTag(if (single) "template_name" else "template_text"),
    )
    Text(stringResource(R.string.template_count, length, limit), style = MaterialTheme.typography.labelMedium,
        color = if (length > limit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}
