package org.jarsi.arkphone.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.ContactAppAction
import org.jarsi.arkphone.telecom.ChatLink

@Composable
internal fun ConnectedApps(actions: List<ContactAppAction>, onOpen: (ContactAppAction) -> Unit) {
    if (actions.isEmpty()) return
    SectionTitle(stringResource(R.string.contact_card_connected_apps))
    SectionCard(true) {
        actions.forEach { action ->
            AppRow(action.label, action.packageName, action.mimeType.contains("whatsapp")) { onOpen(action) }
        }
    }
}

@Composable
internal fun ChatApps(links: List<ChatLink>) {
    if (links.isEmpty()) return
    val context = LocalContext.current
    SectionTitle(stringResource(R.string.open_chat_in))
    SectionCard(true) {
        links.forEach { link ->
            AppRow(link.label, link.packageName, link.packageName.startsWith("com.whatsapp")) {
                context.openAppAction(link.intent())
            }
        }
    }
}

@Composable
private fun AppRow(label: String, packageName: String?, whatsApp: Boolean, onOpen: () -> Unit) {
    ListItem(
        modifier = Modifier.clickableListItem(onOpen),
        colors = transparentListItemColors(),
        headlineContent = { Text(label) },
        leadingContent = { AppActionIcon(packageName, whatsApp) },
    )
}

@Composable
private fun AppActionIcon(packageName: String?, whatsApp: Boolean) {
    val context = LocalContext.current
    // The owning app's real launcher icon; nothing trademarked ships with us.
    val appIcon = remember(packageName) {
        packageName?.let { pkg ->
            runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()
        }
    }
    when {
        appIcon != null -> AsyncImage(
            model = appIcon,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
        )
        whatsApp -> Icon(
            painterResource(R.drawable.ic_whatsapp),
            contentDescription = null,
            tint = Color.Unspecified,
        )
        else -> Icon(Icons.Outlined.Apps, contentDescription = null)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, top = 8.dp, bottom = 4.dp),
    )
}

@Composable
internal fun SectionCard(visible: Boolean, content: @Composable () -> Unit) {
    if (!visible) return
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Column { content() }
    }
}
