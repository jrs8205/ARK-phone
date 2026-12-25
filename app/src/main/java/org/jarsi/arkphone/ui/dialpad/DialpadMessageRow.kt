package org.jarsi.arkphone.ui.dialpad

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.MessageTemplate
import org.jarsi.arkphone.telecom.ChatLink
import org.jarsi.arkphone.ui.components.MessageTemplatePicker
import org.jarsi.arkphone.ui.components.openAppAction
import org.jarsi.arkphone.ui.theme.CallGreen
import org.jarsi.arkphone.ui.theme.WhatsAppDarkContainer
import org.jarsi.arkphone.ui.theme.WhatsAppLightContainer
import org.jarsi.arkphone.ui.theme.WhatsAppOnDarkContainer
import org.jarsi.arkphone.ui.theme.WhatsAppOnLightContainer

private enum class Picker { SMS, CHAT }

@Composable
internal fun DialpadMessageRow(
    field: TextFieldState,
    target: DialpadTarget?,
    templates: List<MessageTemplate>,
    onSms: (String, String?) -> Unit,
    targetReady: Boolean,
    onCall: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val chats = target?.chats.orEmpty()
    var picker by remember(target, targetReady, templates) { mutableStateOf<Picker?>(null) }
    // An input event may have arrived after the last composition.
    fun stillCurrent() = targetReady && target?.sms == compactRecipient(field.text)
    fun open(link: ChatLink, text: String?) {
        picker = null
        if (!stillCurrent()) return
        context.openAppAction((text?.let(link::withText) ?: link).intent())
    }
    // Same three 72 dp items and spacing as DialpadGrid, including the empty slots.
    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        if (target == null) Spacer(Modifier.size(72.dp)) else {
            Tile(stringResource(R.string.dialpad_sms), colors.secondaryContainer, colors.onSecondaryContainer,
                onClick = {
                    if (stillCurrent()) {
                        if (templates.isEmpty()) onSms(target.sms, null) else picker = Picker.SMS
                    }
                }) { Icon(Icons.AutoMirrored.Filled.Message, null) }
        }
        Tile(stringResource(R.string.dialpad_call), CallGreen, Color.White, onClick = onCall) {
            Icon(Icons.Filled.Call, null)
        }
        if (chats.isEmpty()) Spacer(Modifier.size(72.dp)) else {
            val dark = colors.surface.luminance() < colors.onSurface.luminance()
            Tile(stringResource(R.string.call_source_whatsapp),
                if (dark) WhatsAppDarkContainer else WhatsAppLightContainer,
                if (dark) WhatsAppOnDarkContainer else WhatsAppOnLightContainer,
                onClick = {
                    if (stillCurrent()) {
                        if (chats.size == 1 && templates.isEmpty()) open(chats.single(), null)
                        else picker = Picker.CHAT
                    }
                }) {
                // Darken the green bubble on light surfaces while preserving the white handset.
                val filter = remember { ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
                    1f, 0f, 0f, 0f, 0f,
                    .55f, .45f, 0f, 0f, 0f,
                    .55f, 0f, .45f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ))) }
                Image(painterResource(R.drawable.ic_whatsapp), null, Modifier.size(28.dp),
                    colorFilter = if (dark) null else filter)
            }
        }
    }
    val choice = picker ?: return
    if (target == null) return
    val sms = choice == Picker.SMS
    var selected by remember(choice, target) { mutableStateOf(chats.singleOrNull()) }
    MessageTemplatePicker(
        templates, onDismiss = { picker = null },
        firstLabel = when {
            sms -> stringResource(R.string.template_empty)
            templates.isNotEmpty() -> stringResource(R.string.template_chat)
            else -> null
        },
        enabled = sms || selected != null,
        header = {
            if (!sms && chats.size > 1) {
                Column(Modifier.selectableGroup()) {
                    Text(stringResource(R.string.open_chat_in), style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
                    chats.forEach { link ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(selected == link, role = Role.RadioButton) {
                                if (templates.isEmpty()) open(link, null) else selected = link
                            }.padding(horizontal = 24.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (templates.isNotEmpty()) RadioButton(selected == link, onClick = null,
                                modifier = Modifier.padding(end = 12.dp))
                            Text(link.label)
                        }
                    }
                    if (templates.isNotEmpty()) HorizontalDivider()
                }
            }
        },
    ) { text ->
        picker = null
        if (sms) {
            if (stillCurrent()) onSms(target.sms, text)
        } else selected?.let { open(it, text) }
    }
}

@Composable
private fun Tile(label: String, container: Color, content: Color, onClick: () -> Unit, icon: @Composable () -> Unit) {
    val style = MaterialTheme.typography.labelSmall
    val size = rememberTextMeasurer().measure(label, style, softWrap = false).size
    val fits = with(LocalDensity.current) { size.width <= 68.dp.toPx() && size.height <= 32.dp.toPx() }
    FloatingActionButton(
        onClick = onClick, containerColor = container, contentColor = content,
        modifier = Modifier.size(72.dp).semantics { contentDescription = label },
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            icon()
            if (fits) Text(label, style = style, maxLines = 1, modifier = Modifier.clearAndSetSemantics {})
        }
    }
}
