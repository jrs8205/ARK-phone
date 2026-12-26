package org.jarsi.arkphone.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.Contact
import org.jarsi.arkphone.ui.components.ContactAvatar
import org.jarsi.arkphone.ui.components.SearchRow
import org.jarsi.arkphone.ui.components.rememberHaptics
import org.jarsi.arkphone.ui.contactcard.ContactCardActivity
import org.jarsi.arkphone.ui.contacts.ContactsUiState
import org.jarsi.arkphone.ui.contacts.ContactsViewModel
import org.jarsi.arkphone.ui.detail.CallDetailActivity
import org.jarsi.arkphone.ui.recents.RecentsContent
import org.jarsi.arkphone.ui.recents.RecentsFilter
import org.jarsi.arkphone.ui.recents.RecentsFilterChips
import org.jarsi.arkphone.ui.recents.RecentsUiState
import org.jarsi.arkphone.ui.recents.RecentsViewModel
import org.jarsi.arkphone.ui.settings.SettingsActivity
import org.jarsi.arkphone.ui.settings.ArkCallsViewModel
import org.jarsi.arkphone.ui.settings.PermissionBanner
import org.jarsi.arkphone.ui.settings.openFullScreenSettings
import org.jarsi.arkphone.util.PhoneSearch

@Composable
fun HomeScreen(
    onCall: (String) -> Unit,
    onRequestPermissions: () -> Unit,
    recentsViewModel: RecentsViewModel = hiltViewModel(),
    // Own instance: sharing the contacts tab's ViewModel would filter the
    // favorites row by whatever search query is active on that tab.
    contactsViewModel: ContactsViewModel = hiltViewModel(key = "home-favorites"),
    onFocusSearch: (() -> Unit)? = null,
) {
    val arkCalls: ArkCallsViewModel = hiltViewModel()
    val arkState by arkCalls.uiState.collectAsStateWithLifecycle()
    val recentsUiState by recentsViewModel.uiState.collectAsStateWithLifecycle()
    val contactsUiState by contactsViewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        arkCalls.refreshPermissions()
        recentsViewModel.refreshPermissionState()
        contactsViewModel.refreshPermissionState()
        onPauseOrDispose { }
    }
    val context = LocalContext.current
    HomeContent(
        contacts = contactsUiState,
        onOpenFullScreenSettings = if (arkState.showHomeNotice) context::openFullScreenSettings else null,
        onOpenContact = { context.startActivity(ContactCardActivity.intent(context, it)) },
        recentsUiState = recentsUiState,
        onCall = onCall,
        onRequestPermissions = onRequestPermissions,
        onOpenSettings = { context.startActivity(SettingsActivity.intent(context)) },
        onOpenDetails = { number -> context.startActivity(CallDetailActivity.intent(context, number)) },
        onOpenNameDetails = { name -> context.startActivity(CallDetailActivity.nameIntent(context, name)) },
        onWhatsAppCall = recentsViewModel::onWhatsAppCall,
        onQueryChange = recentsViewModel::onQueryChange,
        onFilterChange = recentsViewModel::onFilterChange,
        onFocusSearch = onFocusSearch,
    )
}

@Composable
fun HomeContent(
    contacts: ContactsUiState,
    recentsUiState: RecentsUiState,
    onCall: (String) -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenContact: (Long) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenDetails: (String) -> Unit = {},
    onOpenNameDetails: (String) -> Unit = {},
    onWhatsAppCall: (CallLogEntry) -> Unit = {},
    onQueryChange: (String) -> Unit = {},
    onFilterChange: (RecentsFilter) -> Unit = {},
    onFocusSearch: (() -> Unit)? = null,
    onOpenFullScreenSettings: (() -> Unit)? = null,
) {
    val favorites = if (contacts.hasPermission) contacts.favorites else emptyList()
    val searching = recentsUiState.query.isNotBlank()
    // Frequent contacts are already present here. Keep the sort out of the keystroke path.
    val people = remember(favorites, contacts.others, contacts.hasPermission, searching) {
        if (searching && contacts.hasPermission) {
            (favorites + contacts.others).sortedBy { it.displayName.lowercase() }
        } else {
            emptyList()
        }
    }
    val matches = remember(people, recentsUiState.query) {
        if (searching) {
            people.mapNotNull(PhoneSearch(recentsUiState.query)::match)
        } else {
            emptyList()
        }
    }
    Column(Modifier.fillMaxSize()) {
        SearchRow(
            query = recentsUiState.query,
            onQueryChange = onQueryChange,
            placeholder = stringResource(R.string.recents_search_hint),
            onFocusSearch = onFocusSearch,
            onOpenSettings = onOpenSettings,
        )
        if (onOpenFullScreenSettings != null) {
            Box(Modifier.padding(horizontal = 16.dp)) {
                PermissionBanner(
                    stringResource(R.string.ark_calls_fsi_permission),
                    stringResource(R.string.ark_calls_fsi_permission_button),
                    onOpenFullScreenSettings,
                )
            }
        }
        if (recentsUiState.hasPermission) {
            RecentsFilterChips(
                selected = recentsUiState.filter,
                onSelect = onFilterChange,
                modifier = Modifier.fillMaxWidth(),
                showWhatsApp = recentsUiState.showWhatsAppFilter,
            )
        }
        if (!searching && favorites.isNotEmpty()) {
            Text(
                text = stringResource(R.string.contacts_favorites),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            LazyRow(contentPadding = PaddingValues(horizontal = 12.dp)) {
                items(favorites, key = { it.id }) { contact ->
                    FavoriteItem(contact = contact, onCall = onCall)
                }
            }
            Text(
                text = stringResource(R.string.tab_recents),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        Box(Modifier.weight(1f)) {
            RecentsContent(
                uiState = recentsUiState,
                contactResults = matches,
                savedNumbers = contacts.savedNumbers.takeIf { contacts.hasPermission },
                contactsLoading = contacts.hasPermission && contacts.loading,
                savedNumbersPending = contacts.hasPermission && contacts.savedNumbers == null,
                onOpenContact = onOpenContact,
                onCall = onCall,
                onRequestPermissions = onRequestPermissions,
                onOpenDetails = onOpenDetails,
                onOpenNameDetails = onOpenNameDetails,
                onWhatsAppCall = onWhatsAppCall,
            )
        }
    }
}

@Composable
private fun FavoriteItem(contact: Contact, onCall: (String) -> Unit) {
    val haptics = rememberHaptics()
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .width(72.dp)
            .clickable(enabled = contact.phoneNumber != null) {
                haptics.confirm()
                contact.phoneNumber?.let(onCall)
            }
            .padding(4.dp),
    ) {
        ContactAvatar(contact = contact, size = 56.dp)
        Text(
            text = contact.displayName,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
