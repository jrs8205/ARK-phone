package org.jarsi.arkphone.ui.components

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.SearchEngine

internal val LocalSearchEngine = compositionLocalOf<SearchEngine?> { SearchEngine.GOOGLE }

internal fun webSearchIntent(number: String, engine: SearchEngine, browser: String?): Intent {
    val base = when (engine) {
        SearchEngine.GOOGLE -> "https://www.google.com/search"
        SearchEngine.DUCKDUCKGO -> "https://duckduckgo.com/"
    }
    val uri = base.toUri().buildUpon().appendQueryParameter("q", number).build()
    return Intent(Intent.ACTION_VIEW, uri)
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .setPackage(browser)
}

internal fun PackageManager.defaultBrowser(): String? {
    // Resolve a neutral host, never the search URL (which may be a verified app link).
    val probe = Intent(Intent.ACTION_VIEW, "https://browser.invalid/".toUri())
        .addCategory(Intent.CATEGORY_BROWSABLE)
    val selected = resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
    // A resolver/chooser activity is not a browser.
    return selected.packageName.takeIf { name ->
        name != "android" && queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
            .any { it.activityInfo?.packageName == name }
    }
}

internal fun Context.searchWeb(number: String, engine: SearchEngine = SearchEngine.GOOGLE) =
    openAppAction(webSearchIntent(number, engine, packageManager.defaultBrowser()))

@Composable
internal fun WebSearchButton(number: String, showLabel: Boolean = false) {
    val selected = LocalSearchEngine.current
    var asking by remember(number) { mutableStateOf<SearchEngine?>(null) }
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val label = stringResource(R.string.search_number_web)
    val ask = {
        haptics.click()
        asking = selected
    }
    if (showLabel) {
        OutlinedButton(onClick = ask, enabled = selected != null) {
            Icon(Icons.Outlined.Language, contentDescription = null)
            Text(label, modifier = Modifier.padding(start = 8.dp))
        }
    } else {
        IconButton(modifier = Modifier.size(48.dp), onClick = ask, enabled = selected != null) {
            Icon(Icons.Outlined.Language, contentDescription = label)
        }
    }
    asking?.let { engine ->
        AlertDialog(
            onDismissRequest = { asking = null },
            text = { Text(stringResource(R.string.search_number_question, number, engine.label)) },
            confirmButton = {
                TextButton(onClick = {
                    asking = null
                    haptics.confirm()
                    context.searchWeb(number, engine)
                }) { Text(label) }
            },
            dismissButton = {
                TextButton(onClick = { asking = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}
