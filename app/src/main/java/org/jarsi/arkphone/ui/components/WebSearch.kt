package org.jarsi.arkphone.ui.components

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R

internal fun Context.searchWeb(number: String) =
    openAppAction(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, number))

@Composable
internal fun WebSearchButton(number: String, showLabel: Boolean = false) {
    var asking by remember(number) { mutableStateOf(false) }
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val label = stringResource(R.string.search_number_web)
    val ask = {
        haptics.click()
        asking = true
    }
    if (showLabel) {
        OutlinedButton(onClick = ask) {
            Icon(Icons.Outlined.Language, contentDescription = null)
            Text(label, modifier = Modifier.padding(start = 8.dp))
        }
    } else {
        IconButton(modifier = Modifier.size(48.dp), onClick = ask) {
            Icon(Icons.Outlined.Language, contentDescription = label)
        }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            text = { Text(stringResource(R.string.search_number_question, number)) },
            confirmButton = {
                TextButton(onClick = {
                    asking = false
                    haptics.confirm()
                    context.searchWeb(number)
                }) { Text(label) }
            },
            dismissButton = {
                TextButton(onClick = { asking = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}
