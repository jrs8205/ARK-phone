package org.jarsi.arkphone.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.rememberTextMeasurer
import org.jarsi.arkphone.R

/** Contextual top bar shown while rows are selected: close, count, actions.
 *  Pass zero [windowInsets] when the host already pads the status bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionTopBar(
    count: Int,
    onClose: () -> Unit,
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
    compactCountWhenNeeded: Boolean = false,
    actions: @Composable RowScope.() -> Unit,
) {
    val haptics = rememberHaptics()
    TopAppBar(
        windowInsets = windowInsets,
        navigationIcon = {
            IconButton(
                onClick = {
                    haptics.click()
                    onClose()
                },
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = stringResource(R.string.selection_exit),
                )
            }
        },
        title = {
            val label = pluralStringResource(R.plurals.selection_count, count, count)
            if (compactCountWhenNeeded) {
                BoxWithConstraints {
                    val labelWidth = rememberTextMeasurer().measure(
                        label, style = LocalTextStyle.current, softWrap = false,
                    ).size.width
                    if (labelWidth > constraints.maxWidth) {
                        Box(Modifier.clearAndSetSemantics { contentDescription = label }) {
                            Text(count.toString(), maxLines = 1)
                        }
                    } else {
                        Text(label, maxLines = 1)
                    }
                }
            } else {
                Text(label)
            }
        },
        actions = actions,
    )
}
