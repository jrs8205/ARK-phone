package org.jarsi.arkphone.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.data.MessageTemplate

/** The host supplies any destination choices. The picker only returns a text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageTemplatePicker(
    templates: List<MessageTemplate>,
    onDismiss: () -> Unit,
    firstLabel: String? = null,
    enabled: Boolean = true,
    header: @Composable () -> Unit = {},
    choose: (String?) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth()) {
            item { header() }
            if (firstLabel != null) item { Choice(firstLabel, enabled) { choose(null) } }
            items(templates, key = { it.id }) { row ->
                Choice(row.title, enabled) { choose(row.text) }
            }
        }
    }
}

@Composable
private fun Choice(label: String, enabled: Boolean, click: () -> Unit) {
    Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.bodyLarge,
        color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(horizontal = 24.dp, vertical = 14.dp))
}
