package org.jarsi.arkphone.ui.conversation

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.MessageTemplate

@Composable
internal fun MessageTemplateRow(
    templates: List<MessageTemplate>,
    enterFromField: Boolean,
    onEntryHandled: () -> Unit,
    onRowFocus: (Boolean) -> Unit,
    openPicker: () -> Unit,
    insert: (String) -> Unit,
) {
    val list = rememberLazyListState()
    val first = remember { FocusRequester() }
    if (enterFromField) {
        LaunchedEffect(Unit) {
            // After a swipe the first chip may no longer be composed.
            list.scrollToItem(0)
            first.requestFocus()
            onEntryHandled()
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp)) {
        val rowWidth = maxWidth
        LazyRow(
            state = list,
            modifier = Modifier.fillMaxWidth().testTag("composer_templates")
                .onFocusChanged { onRowFocus(it.hasFocus) }.focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                TemplateChip(stringResource(R.string.message_templates), openPicker,
                    Modifier.focusRequester(first).widthIn(max = rowWidth)) {
                    Icon(Icons.Outlined.Description, null, Modifier.size(AssistChipDefaults.IconSize))
                }
            }
            items(templates, key = { it.id }) { row ->
                TemplateChip(row.title, { insert(row.text) }, Modifier.widthIn(max = 224.dp))
            }
        }
    }
}

@Composable
private fun TemplateChip(title: String, onClick: () -> Unit, modifier: Modifier, icon: (@Composable () -> Unit)? = null) {
    val mode = LocalInputModeManager.current
    AssistChip(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp)
            .focusProperties { canFocus = mode.inputMode == InputMode.Keyboard },
        leadingIcon = icon,
        label = { Text(title, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
    )
}
