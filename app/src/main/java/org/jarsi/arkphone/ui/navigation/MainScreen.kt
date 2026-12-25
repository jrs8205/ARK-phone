package org.jarsi.arkphone.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R
import org.jarsi.arkphone.AppShortcut
import org.jarsi.arkphone.telecom.CallInfo
import org.jarsi.arkphone.telecom.CallStatus
import org.jarsi.arkphone.ui.components.rememberHaptics
import org.jarsi.arkphone.ui.contacts.ContactsScreen
import org.jarsi.arkphone.ui.dialpad.DialpadScreen
import org.jarsi.arkphone.ui.home.HomeScreen
import org.jarsi.arkphone.ui.incall.InCallActivity
import org.jarsi.arkphone.ui.messages.MessagesScreen

enum class MainTab { HOME, KEYPAD, MESSAGES, CONTACTS }

@Composable
fun MainScreen(
    calls: List<CallInfo>,
    onCall: (String) -> Unit,
    onRequestPermissions: () -> Unit,
    showDefaultDialerBanner: Boolean,
    onRequestDefaultDialer: () -> Unit,
    requestedNumber: String? = null,
    onRequestedNumberConsumed: () -> Unit = {},
    messagesRequested: Boolean = false,
    onMessagesRequestConsumed: () -> Unit = {},
    onVoicemail: () -> Unit = {},
    onOpenLocal: (List<String>) -> Unit = {},
    onOpenThread: (Long) -> Unit = {},
    onNewMessage: () -> Unit = {},
    onRequestSmsPermission: () -> Unit = {},
    onRequestSmsRole: () -> Unit = {},
    unreadMessages: Int = 0,
    shortcut: AppShortcut? = null,
    onShortcutConsumed: () -> Unit = {},
    onComposeShortcut: () -> Unit = {},
) {
    var selectedTab by rememberSaveable { mutableStateOf(MainTab.HOME) }
    LaunchedEffect(requestedNumber) {
        if (requestedNumber != null) selectedTab = MainTab.KEYPAD
    }
    // A tap on the Viestit launcher icon lands on the Messages tab.
    LaunchedEffect(messagesRequested) {
        if (messagesRequested) {
            selectedTab = MainTab.MESSAGES
            onMessagesRequestConsumed()
        }
    }
    LaunchedEffect(shortcut) {
        when (shortcut) {
            AppShortcut.NEW_MESSAGE -> {
                selectedTab = MainTab.MESSAGES
                onShortcutConsumed()
                onComposeShortcut()
            }
            AppShortcut.KEYPAD -> {
                selectedTab = MainTab.KEYPAD
                onShortcutConsumed()
            }
            AppShortcut.SEARCH -> selectedTab = MainTab.HOME
            null -> Unit
        }
    }
    BackHandler(enabled = selectedTab != MainTab.HOME) {
        selectedTab = MainTab.HOME
    }
    Scaffold(
        bottomBar = {
            ArkBottomBar(
                selected = selectedTab,
                onSelect = { selectedTab = it },
                unreadMessages = unreadMessages,
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            ReturnToCallBar(calls)
            if (showDefaultDialerBanner) {
                DefaultDialerBanner(onRequestDefaultDialer)
            }
            when (selectedTab) {
                MainTab.HOME -> HomeScreen(
                    onCall = onCall,
                    onRequestPermissions = onRequestPermissions,
                    onFocusSearch = onShortcutConsumed.takeIf { shortcut == AppShortcut.SEARCH },
                )
                MainTab.KEYPAD -> DialpadScreen(
                    onCall = onCall,
                    onRequestSmsRole = onRequestSmsRole,
                    onRequestSmsPermission = onRequestSmsPermission,
                    initialNumber = requestedNumber,
                    onInitialNumberConsumed = onRequestedNumberConsumed,
                    onVoicemail = onVoicemail,
                )
                MainTab.MESSAGES -> MessagesScreen(
                    onOpenLocal = onOpenLocal,
                    onOpenThread = onOpenThread,
                    onNewMessage = onNewMessage,
                    onRequestPermission = onRequestSmsPermission,
                    onRequestSmsRole = onRequestSmsRole,
                )
                MainTab.CONTACTS -> ContactsScreen(onCall = onCall, onRequestPermissions = onRequestPermissions)
            }
        }
    }
}

@Composable
internal fun ReturnToCallBar(calls: List<CallInfo>) {
    val call = calls.firstOrNull { it.status != CallStatus.DISCONNECTED } ?: return
    val caller = call.displayName ?: call.number ?: stringResource(R.string.incall_unknown_caller)
    val context = LocalContext.current
    Surface(
        onClick = { context.startActivity(InCallActivity.intent(context)) },
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(R.string.return_to_call, caller),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@Composable
fun ArkBottomBar(
    selected: MainTab,
    onSelect: (MainTab) -> Unit,
    unreadMessages: Int = 0,
) {
    val haptics = rememberHaptics()
    val select: (MainTab) -> Unit = { tab ->
        haptics.click()
        onSelect(tab)
    }
    NavigationBar {
        NavigationBarItem(
            selected = selected == MainTab.HOME,
            onClick = { select(MainTab.HOME) },
            icon = { Icon(Icons.Filled.Home, contentDescription = null) },
            label = { Text(stringResource(R.string.tab_home)) },
        )
        NavigationBarItem(
            selected = selected == MainTab.KEYPAD,
            onClick = { select(MainTab.KEYPAD) },
            icon = { Icon(Icons.Filled.Dialpad, contentDescription = null) },
            label = { Text(stringResource(R.string.tab_keypad)) },
        )
        NavigationBarItem(
            selected = selected == MainTab.MESSAGES,
            onClick = { select(MainTab.MESSAGES) },
            icon = {
                if (unreadMessages > 0) {
                    BadgedBox(badge = { Badge { Text(unreadMessages.toString()) } }) {
                        Icon(Icons.AutoMirrored.Filled.Message, contentDescription = null)
                    }
                } else {
                    Icon(Icons.AutoMirrored.Filled.Message, contentDescription = null)
                }
            },
            label = { Text(stringResource(R.string.tab_messages)) },
        )
        NavigationBarItem(
            selected = selected == MainTab.CONTACTS,
            onClick = { select(MainTab.CONTACTS) },
            icon = { Icon(Icons.Filled.Contacts, contentDescription = null) },
            label = { Text(stringResource(R.string.tab_contacts)) },
        )
    }
}

@Composable
private fun DefaultDialerBanner(onRequestDefaultDialer: () -> Unit) {
    val haptics = rememberHaptics()
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.banner_not_default),
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    haptics.click()
                    onRequestDefaultDialer()
                },
            ) {
                Text(stringResource(R.string.banner_set_default))
            }
        }
    }
}
