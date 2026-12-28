package org.jarsi.arkphone.ui.contactcard

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.ContactDetails
import org.jarsi.arkphone.looks.usableNumber
import org.jarsi.arkphone.telecom.CallInfo
import org.jarsi.arkphone.telecom.CallStatus
import org.jarsi.arkphone.ui.incall.CallScreen
import org.jarsi.arkphone.ui.incall.InCallUiState
import org.jarsi.arkphone.ui.incall.callColors

private enum class Example(val label: Int) {
    INCOMING(R.string.incall_state_ringing), ACTIVE(R.string.notification_ongoing_title), ARK(R.string.incall_ark_call)
}

@Composable
internal fun LookEditor(
    contact: ContactDetails,
    arkNumber: String?,
    editor: LookEditorViewModel = hiltViewModel(),
    onExit: () -> Unit,
) {
    val state by editor.state.collectAsStateWithLifecycle()
    var example by rememberSaveable { mutableStateOf<Example?>(null) }
    val scroll = rememberScrollState()
    val resolver = LocalContext.current.contentResolver
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) editor.pick(resolver, uri)
    }
    LaunchedEffect(contact.id) { editor.open(contact.id) }
    val leave = { editor.close(); onExit() }
    LaunchedEffect(state.saved) { if (state.saved) leave() }
    val back = {
        if (example != null) example = null
        else if (!state.busy) {
            if (editor.hasChanges()) editor.showSavePrompt(true) else leave()
        }
    }
    BackHandler { back() }
    if (state.askToSave) {
        val cancel = { editor.showSavePrompt(false) }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(R.string.look_save_question)) },
            confirmButton = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    Button(onClick = editor::save, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.look_save))
                    }
                    TextButton(onClick = leave, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.look_discard_changes))
                    }
                    TextButton(onClick = cancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            },
        )
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back, enabled = !state.busy) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.settings_back))
                }
                Text(stringResource(if (example == null) R.string.look_customise else R.string.look_preview),
                    style = MaterialTheme.typography.titleLarge)
            }
            val mode = example
            if (mode != null) {
                val ark = mode == Example.ARK
                val ongoing = mode == Example.ACTIVE
                val number = if (ark) arkNumber else contact.phones.firstOrNull { usableNumber(it.value) }?.value
                CallScreen(
                    InCallUiState(
                        call = CallInfo("preview", number, contact.displayName,
                            if (ongoing) CallStatus.ACTIVE else CallStatus.RINGING, null, viaArkCall = ark),
                        look = state.look, elapsed = if (ongoing) "01:23" else null,
                        callerContactId = contact.id, callerPhotoUri = contact.photoUri,
                        simLabel = if (ark) null else "1",
                    ),
                    actions = null,
                )
                return@Column
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let {
                Text(stringResource(it), Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
            }
            Column(Modifier.weight(1f).verticalScroll(scroll).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(contact.displayName, style = MaterialTheme.typography.titleMedium)
                val picture = state.look.bitmap
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = {
                            try {
                                picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                            } catch (_: android.content.ActivityNotFoundException) {
                                editor.pickerUnavailable()
                            }
                        },
                        modifier = Modifier.weight(1f), enabled = !state.busy,
                    ) { Text(stringResource(R.string.look_pick)) }
                    if (picture != null) {
                        Image(
                            remember(picture) { picture.asImageBitmap() }, contentDescription = null,
                            modifier = Modifier.size(72.dp).clip(RoundedCornerShape(12.dp)).testTag("look_thumbnail"),
                            contentScale = ContentScale.Crop,
                        )
                    }
                }
                if (picture != null) {
                    TextButton(onClick = editor::removePicture, enabled = !state.busy) {
                        Text(stringResource(R.string.look_remove))
                    }
                }
                Text(stringResource(R.string.look_colour), style = MaterialTheme.typography.titleMedium)
                Column(Modifier.selectableGroup()) {
                    for ((id, color) in callColors) {
                        val checked = id == state.look.color
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(checked, !state.busy, Role.RadioButton) { editor.colour(id) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(checked, onClick = null, modifier = Modifier.padding(12.dp))
                            Box(Modifier.size(32.dp).background(color.background, CircleShape)
                                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
                            Text(stringResource(color.name), Modifier.padding(start = 12.dp))
                        }
                    }
                }
                TextButton(onClick = editor::defaultLook, enabled = !state.busy) {
                    Text(stringResource(R.string.look_default))
                }
                Text(stringResource(R.string.look_preview), style = MaterialTheme.typography.titleMedium)
                for (option in Example.entries) {
                    if (option == Example.ARK && !usableNumber(arkNumber)) continue
                    OutlinedButton(onClick = { example = option }, modifier = Modifier.fillMaxWidth(), enabled = !state.busy) {
                        Text(stringResource(option.label))
                    }
                }
                Button(onClick = editor::save, modifier = Modifier.fillMaxWidth(), enabled = !state.busy) {
                    Text(stringResource(R.string.look_save))
                }
            }
        }
    }
}
