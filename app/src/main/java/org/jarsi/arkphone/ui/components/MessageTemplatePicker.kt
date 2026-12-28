package org.jarsi.arkphone.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
        LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 12.dp)) {
            item { header() }
            if (firstLabel != null) item {
                MessageTemplateCard(firstLabel, enabled = enabled) { choose(null) }
            }
            items(templates, key = { it.id }) { row ->
                MessageTemplateCard(row.title, row.previewText, enabled) { choose(row.text) }
            }
        }
    }
}
