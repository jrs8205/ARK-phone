package org.jarsi.arkphone.ui.conversation

import android.telephony.SmsMessage
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.SimCard

@Composable
internal fun ComposerOptions(
    cards: List<SimCard>,
    selected: Int?,
    onChoose: () -> Unit,
    smsBody: String?,
    onTemplate: (() -> Unit)? = null,
) {
    val count = remember(smsBody) {
        smsBody?.trim()?.takeIf { it.isNotEmpty() }?.let {
            SmsMessage.calculateLength(it, false).takeIf { length -> length[2] <= 10 || length[0] > 1 }
        }
    }
    if (cards.size < 2 && count == null && onTemplate == null) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (onTemplate != null) {
            IconButton(onClick = onTemplate, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.Description, stringResource(R.string.message_templates))
            }
        }
        Box(Modifier.weight(1f)) {
            if (cards.size > 1) {
                val sim = cards.firstOrNull { it.subscriptionId == selected }
                TextButton(onClick = onChoose, modifier = Modifier.testTag("composer_sim"),
                    contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text(if (sim == null) stringResource(R.string.schedule_sim) else simLabel(sim),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (count != null) {
            val left = pluralStringResource(R.plurals.sms_remaining, count[2], count[2])
            val parts = pluralStringResource(R.plurals.sms_parts, count[0], count[0])
            Text("${count[2]} / ${count[0]}", style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.testTag("sms_count").clearAndSetSemantics { contentDescription = "$left $parts" })
        }
    }
}

@Composable
private fun simLabel(card: SimCard): String =
    listOfNotNull(stringResource(R.string.sim_slot_physical, card.slotIndex + 1),
        card.displayName ?: card.carrierName).joinToString(" · ")

@Composable
internal fun SimPicker(sims: ConversationSims) {
    val select = sims.prompt ?: return
    val close = { sims.prompt = null }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.schedule_sim)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                sims.cards.forEach { card ->
                    TextButton(onClick = { close(); select(card.subscriptionId) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(simLabel(card))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(close) { Text(stringResource(R.string.common_cancel)) } },
    )
}
