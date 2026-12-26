package org.jarsi.arkphone.ui.dialpad

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.MessageTemplate
import org.jarsi.arkphone.ui.components.clickableListItem
import org.jarsi.arkphone.ui.components.openContactEditor
import org.jarsi.arkphone.ui.components.rememberHaptics

@Composable
fun DialpadScreen(
    onCall: (String) -> Unit,
    viewModel: DialpadViewModel = hiltViewModel(),
    initialNumber: String? = null,
    onInitialNumberConsumed: () -> Unit = {},
    onVoicemail: () -> Unit = {},
    onRequestSmsRole: () -> Unit = {},
    onRequestSmsPermission: () -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.refreshContacts()
        onPauseOrDispose { }
    }
    val messaging = viewModel.messaging
    val templates = messaging?.templates?.collectAsStateWithLifecycle(initialValue = null)?.value
    val raw = viewModel.field.text.toString()
    // Keep the last layout while checking an edit. Only the current check can enable it.
    var target by remember(messaging) { mutableStateOf<DialpadTarget?>(null) }
    var targetReady by remember(raw, messaging) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(raw, messaging) {
        val job = scope.launch {
            val result = messaging?.resolve(raw)
            if (viewModel.field.text.toString() == raw) {
                target = result
                targetReady = true
            }
        }
        onPauseOrDispose {
            job.cancel()
            targetReady = false
        }
    }
    LaunchedEffect(initialNumber) {
        if (initialNumber != null) {
            viewModel.setNumber(initialNumber)
            onInitialNumberConsumed()
        }
    }
    val context = LocalContext.current
    var showImeis by remember { mutableStateOf(false) }
    LaunchedEffect(viewModel) {
        viewModel.userCodes.collect { code ->
            when (code) {
                DialpadCode.Imei -> showImeis = true
                is DialpadCode.Secret -> try {
                    viewModel.telephony.sendSpecialCode(code.digits)
                } catch (_: RuntimeException) {
                    // The dialer role or telephony service may have gone away.
                    return@collect
                }
            }
            viewModel.onClear()
        }
    }
    if (showImeis) ImeiDialog(viewModel.telephony) { showImeis = false }
    var pendingSpeedDialDigit by rememberSaveable { mutableStateOf<Int?>(null) }
    val speedDialPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val digit = pendingSpeedDialDigit
        pendingSpeedDialDigit = null
        val uri = result.data?.data
        if (digit != null && result.resultCode == Activity.RESULT_OK && uri != null) {
            phoneNumberFromPickedUri(context, uri)?.let { viewModel.saveSpeedDial(digit, it) }
        }
    }
    Surface(Modifier.fillMaxSize()) {
        DialpadContent(
            uiState = uiState,
            field = viewModel.field,
            clipboard = { ClipboardSuggestion(viewModel) },
            countryIso = viewModel.countryIso,
            onKey = viewModel::onKey,
            onDelete = viewModel::onDelete,
            onCall = {
                val number = viewModel.field.text.toString()
                if (dialpadCode(number) == null) onCall(number)
                else Toast.makeText(context, R.string.dialpad_type_code, Toast.LENGTH_SHORT).show()
            },
            onSuggestion = { number -> viewModel.setNumber(number) },
            target = target.takeIf { templates != null },
            targetReady = targetReady,
            templates = templates.orEmpty(),
            onSms = { number, body ->
                messaging?.openSms(context, number, body, onRequestSmsRole, onRequestSmsPermission)
            },
            onClear = viewModel::onClear,
            onVoicemail = onVoicemail,
            onSpeedDial = { digit ->
                val assigned = uiState.speedDial[digit]
                if (assigned != null) {
                    onCall(assigned.filterNot(Char::isDialSeparator))
                } else {
                    pendingSpeedDialDigit = digit
                    runCatching {
                        speedDialPicker.launch(
                            Intent(
                                Intent.ACTION_PICK,
                                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                            ),
                        )
                    }
                }
            },
        )
    }
}

private fun phoneNumberFromPickedUri(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(
        uri,
        arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
        null, null, null,
    )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
}.getOrNull()

@Composable
fun DialpadContent(
    uiState: DialpadUiState,
    field: TextFieldState,
    countryIso: String,
    onKey: (Char) -> Unit,
    onDelete: () -> Unit,
    onCall: () -> Unit,
    onSuggestion: (String) -> Unit,
    onVoicemail: () -> Unit = {},
    onSpeedDial: (Int) -> Unit = {},
    onClear: () -> Unit = {},
    target: DialpadTarget? = null,
    targetReady: Boolean = true,
    templates: List<MessageTemplate> = emptyList(),
    onSms: (String, String?) -> Unit = { _, _ -> },
    clipboard: @Composable () -> Unit = {},
) {
    val haptics = rememberHaptics()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 600.dp
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 16.dp),
            verticalArrangement = Arrangement.Bottom,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            LazyColumn(Modifier.weight(1f, fill = true)) {
                items(uiState.suggestions, key = { it.id }) { contact ->
                    ListItem(
                        modifier = Modifier.clickableListItem {
                            contact.phoneNumber?.let(onSuggestion)
                        },
                        headlineContent = { Text(contact.displayName) },
                        supportingContent = { contact.phoneNumber?.let { Text(it) } },
                    )
                }
                items(uiState.historySuggestions, key = { it.number }) { suggestion ->
                    ListItem(
                        modifier = Modifier.clickableListItem { onSuggestion(suggestion.number) },
                        leadingContent = { Icon(Icons.Filled.History, contentDescription = null) },
                        headlineContent = { Text(suggestion.display) },
                        supportingContent = {
                            Text(stringResource(R.string.dialpad_history_suggestion))
                        },
                    )
                }
                val saveNumber = uiState.saveNumber
                if (saveNumber != null && field.text.toString() == saveNumber) {
                    item(key = "save-contact") {
                        val context = LocalContext.current
                        ListItem(
                            modifier = Modifier.clickableListItem {
                                if (field.text.toString() == saveNumber) {
                                    context.openContactEditor(saveNumber, null, null)
                                }
                            },
                            leadingContent = { Icon(Icons.Filled.PersonAdd, contentDescription = null) },
                            headlineContent = { Text(stringResource(R.string.add_to_contacts)) },
                        )
                    }
                }
            }
            if (field.text.isEmpty()) clipboard()
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth().padding(vertical = if (compact) 4.dp else 16.dp),
            ) {
                Row(
                    modifier = Modifier.padding(start = 24.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialpadNumberField(field, countryIso, Modifier.weight(1f))
                    val clearLabel = stringResource(R.string.dialpad_clear)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .clip(CircleShape)
                            .combinedClickable(
                                onClick = {
                                    haptics.click()
                                    onDelete()
                                },
                                onLongClickLabel = clearLabel,
                                onLongClick = {
                                    haptics.longPress()
                                    onClear()
                                },
                            )
                            .padding(12.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Backspace,
                            contentDescription = stringResource(R.string.dialpad_delete),
                        )
                    }
                }
            }
            DialpadGrid(
                compact = compact, alignWithActions = compact,
                onKey = onKey, onVoicemail = onVoicemail, onSpeedDial = onSpeedDial,
            )
            DialpadMessageRow(field, target, templates, onSms, targetReady) {
                haptics.confirm()
                onCall()
            }
        }
    }
}
