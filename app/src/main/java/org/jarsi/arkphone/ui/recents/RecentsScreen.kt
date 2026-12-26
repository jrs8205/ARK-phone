package org.jarsi.arkphone.ui.recents

import android.text.format.DateUtils
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import org.jarsi.arkphone.ui.components.WebSearchButton
import org.jarsi.arkphone.util.SavedNumbers
import org.jarsi.arkphone.util.isContactNumber
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.Block
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.data.model.CallType
import org.jarsi.arkphone.data.model.Contact
import org.jarsi.arkphone.data.model.SimAccount
import org.jarsi.arkphone.data.simLabelFor
import org.jarsi.arkphone.ui.components.CallRowIcon
import org.jarsi.arkphone.ui.components.RowCard
import org.jarsi.arkphone.ui.components.clickableListItem
import org.jarsi.arkphone.ui.components.rememberHaptics
import org.jarsi.arkphone.ui.components.transparentListItemColors
import org.jarsi.arkphone.ui.contacts.ContactRow

@StringRes
internal fun callTypeLabelRes(type: CallType): Int = when (type) {
    CallType.INCOMING -> R.string.call_type_incoming
    CallType.OUTGOING -> R.string.call_type_outgoing
    CallType.MISSED -> R.string.call_type_missed
    CallType.REJECTED -> R.string.call_type_rejected
    CallType.BLOCKED -> R.string.call_type_blocked
    CallType.OTHER -> R.string.call_type_other
}

/** The filter chip row for the call history list. Scrolls horizontally so
 *  the chips never squeeze together on narrow screens. */
@Composable
fun RecentsFilterChips(
    selected: RecentsFilter,
    onSelect: (RecentsFilter) -> Unit,
    modifier: Modifier = Modifier,
    showWhatsApp: Boolean = true,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        RecentsFilterChip(selected, RecentsFilter.ALL, R.string.recents_filter_all, onSelect)
        RecentsFilterChip(selected, RecentsFilter.MISSED, R.string.recents_filter_missed, onSelect)
        RecentsFilterChip(selected, RecentsFilter.OUTGOING, R.string.recents_filter_outgoing, onSelect)
        RecentsFilterChip(selected, RecentsFilter.BLOCKED, R.string.recents_filter_blocked, onSelect)
        if (showWhatsApp) {
            RecentsFilterChip(selected, RecentsFilter.WHATSAPP, R.string.call_source_whatsapp, onSelect)
        }
    }
}

@Composable
private fun RecentsFilterChip(
    selected: RecentsFilter,
    filter: RecentsFilter,
    @StringRes labelRes: Int,
    onSelect: (RecentsFilter) -> Unit,
) {
    val haptics = rememberHaptics()
    FilterChip(
        selected = selected == filter,
        onClick = {
            haptics.click()
            onSelect(filter)
        },
        label = { Text(stringResource(labelRes)) },
    )
}

@Composable
fun RecentsContent(
    uiState: RecentsUiState,
    onCall: (String) -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenDetails: (String) -> Unit = {},
    onOpenNameDetails: (String) -> Unit = {},
    onWhatsAppCall: (CallLogEntry) -> Unit = {},
    contactResults: List<Contact> = emptyList(),
    contactsLoading: Boolean = false,
    savedNumbers: SavedNumbers? = null,
    savedNumbersPending: Boolean = false,
    onOpenContact: (Long) -> Unit = {},
) {
    val searching = uiState.query.isNotBlank()
    val calls = if (uiState.hasPermission) uiState.entries else emptyList()
    when {
        uiState.loading || (searching && contactsLoading) -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        !uiState.hasPermission && contactResults.isEmpty() -> Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val haptics = rememberHaptics()
            Text(
                text = stringResource(R.string.recents_no_permission),
                style = MaterialTheme.typography.bodyLarge,
            )
            Button(
                onClick = {
                    haptics.click()
                    onRequestPermissions()
                },
                modifier = Modifier.padding(top = 16.dp),
            ) {
                Text(stringResource(R.string.common_grant_access))
            }
        }
        calls.isEmpty() && contactResults.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                stringResource(if (searching) R.string.search_no_results else R.string.recents_empty),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        else -> {
            val listState = rememberLazyListState()
            val newestId = calls.firstOrNull()?.entry?.id
            LaunchedEffect(uiState.query) {
                if (searching) listState.scrollToItem(0)
            }
            // Keyed items anchor the viewport to the previously-first row, so
            // a freshly logged call would land hidden above it. When the list
            // sits at the top, keep it pinned to the newest call; a deeper
            // scroll position is left alone.
            LaunchedEffect(newestId, contactResults.firstOrNull()?.id) {
                if (listState.firstVisibleItemIndex <= 1) {
                    listState.scrollToItem(0)
                }
            }
            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                if (contactResults.isNotEmpty()) {
                    item(key = "contacts") { SearchHeading(R.string.tab_contacts) }
                    items(contactResults, key = { "contact-${it.id}" }) { contact ->
                        ContactRow(contact, onCall, onOpenContact)
                    }
                }
                if (searching && calls.isNotEmpty()) {
                    item(key = "calls") { SearchHeading(R.string.tab_recents) }
                }
                items(calls, key = { it.entry.id }) { grouped ->
                    RecentsRow(
                        grouped = grouped,
                        showSearch = !contactsLoading && !savedNumbersPending &&
                            isContactNumber(grouped.entry.number) &&
                            savedNumbers?.contains(grouped.entry.number) != true,
                        simAccounts = uiState.simAccounts,
                        onCall = onCall,
                        onOpenDetails = onOpenDetails,
                        onOpenNameDetails = onOpenNameDetails,
                        onWhatsAppCall = onWhatsAppCall,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchHeading(@StringRes label: Int) {
    Text(
        stringResource(label),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun RecentsRow(
    grouped: GroupedCallLogEntry,
    showSearch: Boolean,
    simAccounts: List<SimAccount>,
    onCall: (String) -> Unit,
    onOpenDetails: (String) -> Unit,
    onOpenNameDetails: (String) -> Unit,
    onWhatsAppCall: (CallLogEntry) -> Unit,
) {
    RowCard(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        RecentsRowItem(
            grouped,
            showSearch,
            simAccounts,
            onCall,
            onOpenDetails,
            onOpenNameDetails,
            onWhatsAppCall,
        )
    }
}

@Composable
private fun RecentsRowItem(
    grouped: GroupedCallLogEntry,
    showSearch: Boolean,
    simAccounts: List<SimAccount>,
    onCall: (String) -> Unit,
    onOpenDetails: (String) -> Unit,
    onOpenNameDetails: (String) -> Unit,
    onWhatsAppCall: (CallLogEntry) -> Unit,
) {
    val entry = grouped.entry
    val haptics = rememberHaptics()
    val typeLabel = stringResource(callTypeLabelRes(entry.type))
    val sourceSuffix = if (entry.source == CallSource.WHATSAPP) {
        " · " + stringResource(R.string.call_source_whatsapp)
    } else {
        ""
    }
    val wifiSuffix = if (entry.wasWifiCall) {
        " · " + stringResource(R.string.call_feature_wifi)
    } else {
        ""
    }
    val arkSuffix = if (entry.viaArkCall) {
        " · " + stringResource(R.string.call_feature_ark)
    } else {
        ""
    }
    val simSuffix = simLabelFor(entry.simAccountId, simAccounts)?.let { " · $it" }.orEmpty()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val copiedText = stringResource(R.string.number_copied)
    val actions: @Composable () -> Unit = {
        Row {
            if (showSearch) WebSearchButton(entry.number)
            if (entry.source == CallSource.WHATSAPP) {
                IconButton(
                    modifier = Modifier.size(48.dp),
                    onClick = {
                        haptics.confirm()
                        onWhatsAppCall(entry)
                    },
                ) {
                    Icon(
                        painterResource(R.drawable.ic_whatsapp),
                        contentDescription = stringResource(R.string.call_whatsapp),
                        tint = Color.Unspecified,
                    )
                }
            } else {
                IconButton(
                    modifier = Modifier.size(48.dp),
                    onClick = {
                        haptics.confirm()
                        onCall(entry.number)
                    },
                ) {
                    CallRowIcon(entry.number)
                }
            }
        }
    }
    BoxWithConstraints {
        val below = showSearch && maxWidth < 180.dp + 100.dp * LocalDensity.current.fontScale
        Column {
            ListItem(
                colors = transparentListItemColors(),
                modifier = Modifier.clickableListItem(
                    onClick = {
                        when {
                            entry.number.isNotBlank() -> onOpenDetails(entry.number)
                            entry.source == CallSource.WHATSAPP && entry.displayName != null ->
                                onOpenNameDetails(entry.displayName)
                            else -> Unit
                        }
                    },
                    onLongClick = {
                        if (entry.number.isNotBlank()) {
                            clipboard.setText(AnnotatedString(entry.number))
                            Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                        }
                    },
                ),
                headlineContent = {
                    val name = entry.displayName
                        ?: entry.number.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.call_log_unknown_caller)
                    Text(if (grouped.count > 1) "$name (${grouped.count})" else name)
                },
                supportingContent = {
                    Text(
                        text = typeLabel + " · " +
                            DateUtils.getRelativeTimeSpanString(entry.timestampMillis) +
                            sourceSuffix + wifiSuffix + arkSuffix + simSuffix,
                        color = if (entry.type == CallType.MISSED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
                leadingContent = {
                    val icon = when (entry.type) {
                        CallType.OUTGOING -> Icons.AutoMirrored.Filled.CallMade
                        CallType.BLOCKED -> Icons.Filled.Block
                        CallType.MISSED, CallType.REJECTED -> Icons.AutoMirrored.Filled.CallMissed
                        else -> Icons.AutoMirrored.Filled.CallReceived
                    }
                    Icon(icon, contentDescription = typeLabel)
                },
                trailingContent = if (below) null else actions,
            )
            if (below) {
                Box(Modifier.align(Alignment.End).padding(end = 16.dp, bottom = 4.dp)) { actions() }
            }
        }
    }
}
