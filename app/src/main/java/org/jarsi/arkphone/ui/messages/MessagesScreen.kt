package org.jarsi.arkphone.ui.messages

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.jarsi.arkphone.R
import org.jarsi.arkphone.ui.components.ContactAvatar
import org.jarsi.arkphone.ui.components.RowCard
import org.jarsi.arkphone.ui.components.SearchRow
import org.jarsi.arkphone.ui.components.SelectionTopBar
import org.jarsi.arkphone.ui.components.clickableListItem
import org.jarsi.arkphone.ui.components.rememberHaptics
import org.jarsi.arkphone.ui.components.transparentListItemColors
import org.jarsi.arkphone.ui.settings.SettingsActivity

@Composable
fun MessagesScreen(
    onOpenThread: (Long) -> Unit,
    onNewMessage: () -> Unit,
    onRequestPermission: () -> Unit,
    onRequestSmsRole: () -> Unit = {},
    onOpenLocal: (List<String>) -> Unit = {},
) {
    val viewModel: MessagesViewModel = hiltViewModel()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val deleteFailed by viewModel.deleteFailed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    if (deleteFailed) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDeleteFailure,
            text = { Text(stringResource(R.string.conversation_delete_failed)) },
            confirmButton = {
                TextButton(viewModel::dismissDeleteFailure) { Text(stringResource(R.string.common_ok)) }
            },
        )
    }
    LifecycleResumeEffect(Unit) {
        viewModel.refreshPermissionState()
        onPauseOrDispose { }
    }
    MessagesContent(
        uiState = uiState,
        onQueryChange = viewModel::onQueryChange,
        onOpenThread = onOpenThread,
        onOpenLocal = onOpenLocal,
        onNewMessage = onNewMessage,
        onRequestPermission = onRequestPermission,
        onRequestSmsRole = onRequestSmsRole,
        onOpenSettings = { context.startActivity(SettingsActivity.intent(context)) },
        onToggleSelection = viewModel::onToggleSelection,
        onSelectAll = viewModel::onSelectAll,
        onClearSelection = viewModel::onClearSelection,
        onDeleteSelected = viewModel::onDeleteSelected,
    )
}

@Composable
fun MessagesContent(
    uiState: MessagesUiState,
    onQueryChange: (String) -> Unit,
    onOpenThread: (Long) -> Unit,
    onNewMessage: () -> Unit,
    onRequestPermission: () -> Unit,
    onRequestSmsRole: () -> Unit = {},
    onOpenLocal: (List<String>) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onToggleSelection: (Long) -> Unit = {},
    onSelectAll: () -> Unit = {},
    onClearSelection: () -> Unit = {},
    onDeleteSelected: () -> Unit = {},
) {
    val times = rememberMessageTimes()
    val haptics = rememberHaptics()
    var confirmBulkDelete by remember { mutableStateOf(false) }
    BackHandler(enabled = uiState.selectionActive) { onClearSelection() }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (uiState.selectionActive) {
                // The main scaffold already pads the status bar above this column.
                SelectionTopBar(
                    count = uiState.selectedThreadIds.size,
                    onClose = onClearSelection,
                    windowInsets = WindowInsets(0.dp),
                ) {
                    val allSelected = uiState.conversations.isNotEmpty() &&
                        uiState.conversations.all {
                            it.conversation.threadId in uiState.selectedThreadIds
                        }
                    IconButton(
                        onClick = {
                            haptics.click()
                            onSelectAll()
                        },
                    ) {
                        Icon(
                            if (allSelected) Icons.Filled.Deselect else Icons.Filled.SelectAll,
                            contentDescription = stringResource(
                                if (allSelected) {
                                    R.string.selection_deselect_all
                                } else {
                                    R.string.selection_select_all
                                },
                            ),
                        )
                    }
                    IconButton(
                        onClick = {
                            haptics.click()
                            confirmBulkDelete = true
                        },
                    ) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = stringResource(R.string.common_delete),
                        )
                    }
                }
            } else {
                SearchRow(
                    query = uiState.query,
                    onQueryChange = onQueryChange,
                    placeholder = stringResource(R.string.messages_search_placeholder),
                    onOpenSettings = onOpenSettings,
                )
            }
            if (!uiState.loading && !uiState.isDefaultSmsApp) {
                SmsRoleBanner(onRequestSmsRole)
            }
            when {
                uiState.loading -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
                !uiState.hasReadSmsPermission -> Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(R.string.messages_permission_rationale),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Button(
                        onClick = {
                            haptics.click()
                            onRequestPermission()
                        },
                        modifier = Modifier.padding(top = 16.dp).testTag("grant_sms"),
                    ) {
                        Text(stringResource(R.string.common_grant_access))
                    }
                }
                uiState.conversations.isEmpty() -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.messages_empty),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                else -> {
                    val listState = rememberLazyListState()
                    val firstThreadId =
                        uiState.conversations.firstOrNull()?.conversation?.threadId
                    // The lazy list anchors to the previously first row's
                    // key, so a conversation bumped to the top would hide
                    // above the viewport. A list resting at the top follows
                    // the newcomer; a reading position further down is left
                    // alone.
                    LaunchedEffect(firstThreadId) {
                        if (listState.firstVisibleItemIndex <= 1) {
                            listState.scrollToItem(0)
                        }
                    }
                    LazyColumn(Modifier.fillMaxSize(), state = listState) {
                        items(uiState.conversations, key = { it.conversation.threadId }) { item ->
                            val threadId = item.conversation.threadId
                            ConversationRow(
                                item = item,
                                timestamp = times.listLabel(item.conversation.timestampMillis),
                                selectionActive = uiState.selectionActive,
                                selected = threadId in uiState.selectedThreadIds,
                                onClick = {
                                    if (uiState.selectionActive) {
                                        onToggleSelection(threadId)
                                    } else if (threadId < 0) {
                                        onOpenLocal(item.conversation.addresses)
                                    } else {
                                        onOpenThread(threadId)
                                    }
                                },
                                onLongPress = { onToggleSelection(threadId) },
                            )
                        }
                    }
                }
            }
        }
        if (!uiState.selectionActive) {
            FloatingActionButton(
                onClick = {
                    haptics.confirm()
                    onNewMessage()
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(24.dp),
            ) {
                Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.messages_new))
            }
        }
    }
    if (confirmBulkDelete) {
        val count = uiState.selectedThreadIds.size
        AlertDialog(
            onDismissRequest = { confirmBulkDelete = false },
            title = {
                Text(pluralStringResource(R.plurals.conversations_delete_confirm_title, count, count))
            },
            text = {
                val message = pluralStringResource(R.plurals.conversations_delete_confirm_text, count, count)
                val warn = uiState.conversations.any {
                    it.conversation.threadId in uiState.selectedThreadIds && it.hasSchedules
                }
                Text(if (warn) message + "\n" + stringResource(R.string.schedule_delete_warning) else message)
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmBulkDelete = false
                        onDeleteSelected()
                    },
                ) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmBulkDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun SmsRoleBanner(onRequestSmsRole: () -> Unit) {
    val haptics = rememberHaptics()
    // Shaped and inset like the conversation cards below it so the banner
    // reads as part of the list instead of a strip glued to the search bar.
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(top = 8.dp, bottom = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.messages_banner_not_default),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    haptics.click()
                    onRequestSmsRole()
                },
            ) {
                Text(stringResource(R.string.messages_banner_set_default))
            }
        }
    }
}

@Composable
private fun ConversationRow(
    item: ConversationItem,
    timestamp: String,
    selectionActive: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
) {
    val conversation = item.conversation
    RowCard(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        ListItem(
            colors = transparentListItemColors(),
            modifier = Modifier.clickableListItem(
                onClick = onClick,
                onLongClick = onLongPress,
            ),
            leadingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (selectionActive) {
                        Checkbox(
                            checked = selected,
                            onCheckedChange = null,
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .testTag("select_conversation"),
                        )
                    }
                    ContactAvatar(
                        displayName = item.title.ifBlank { null },
                        photoUri = item.photoUri,
                    )
                }
            },
            headlineContent = {
                Text(
                    text = item.title.ifBlank { stringResource(R.string.call_log_unknown_caller) },
                    fontWeight = if (conversation.unread) FontWeight.Bold else null,
                )
            },
            supportingContent = {
                conversation.snippet?.let { snippet ->
                    Text(
                        text = buildAnnotatedString {
                            if (item.hasDraft) {
                                withStyle(SpanStyle(MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)) {
                                    append(stringResource(R.string.draft_label))
                                }
                                append(" ")
                            }
                            append(snippet)
                        },
                        maxLines = 1,
                        fontWeight = if (conversation.unread) FontWeight.Bold else null,
                    )
                }
            },
            trailingContent = {
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = timestamp,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    if (item.hasSchedules) {
                        Icon(Icons.Filled.Schedule, stringResource(R.string.schedule_clock),
                            modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                    if (conversation.unread) {
                        Box(
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .size(10.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape)
                                .testTag("unread"),
                        )
                    }
                }
            },
        )
    }
}
