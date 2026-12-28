package org.jarsi.arkphone.ui.incall

import android.text.format.DateUtils
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Density
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Message
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.telecom.CallStatus
import org.jarsi.arkphone.ui.components.ContactAvatar
import org.jarsi.arkphone.ui.components.clickableListItem
import org.jarsi.arkphone.ui.components.rememberHaptics
import org.jarsi.arkphone.ui.dialpad.DialpadGrid
import org.jarsi.arkphone.ui.theme.CallGreen
import org.jarsi.arkphone.ui.theme.CallDeclineRed

/** A null action sink is the editor preview. It has no clickable semantics,
 * no contact navigation, no reply dialog and no access to the controller. */
@Composable
fun CallScreen(
    uiState: InCallUiState,
    actions: InCallActions?,
    onOpenContactCard: (Long) -> Unit = {},
) {
    val picture = uiState.look?.bitmap
    val colors = callScheme(MaterialTheme.colorScheme, uiState.look?.color, picture != null)
    val customised = colors !== MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().background(colors.surface)) {
        if (picture != null) {
            Image(remember(picture) { picture.asImageBitmap() }, null, Modifier.matchParentSize(),
                contentScale = ContentScale.Crop)
            Box(Modifier.matchParentSize().background(PictureVeil))
        }
        MaterialTheme(colorScheme = colors) {
            CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
                key(uiState.call?.id) { CallContent(uiState, actions, onOpenContactCard, customised) }
            }
        }
    }
}

@Composable
private fun CallContent(uiState: InCallUiState, actions: InCallActions?, onOpenContactCard: (Long) -> Unit, customised: Boolean) {
    val call = uiState.call
    val ringing = call?.status == CallStatus.RINGING
    val keypadOpen = uiState.showKeypad && !ringing
    val haptics = rememberHaptics()
    CallLayout(ringing, keypadOpen, body = {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(top = if (keypadOpen) 0.dp else 48.dp),
            ) {
                val contactId = uiState.callerContactId
                // Telecom only provides the contact name from API 30 on; the
                // contacts-lookup name backs it up for older devices.
                val callerName = if (call?.viaArkCall == true) {
                    uiState.callerDisplayName ?: call.displayName
                } else call?.displayName ?: uiState.callerDisplayName
                val number = call?.number?.takeIf { call.canIdentify || call.viaArkCall }
                ContactAvatar(
                    displayName = callerName,
                    photoUri = uiState.callerPhotoUri,
                    size = if (keypadOpen) 48.dp else 112.dp,
                    initialTextStyle = if (keypadOpen) MaterialTheme.typography.titleLarge else MaterialTheme.typography.displaySmall,
                    modifier = Modifier
                        .padding(bottom = if (keypadOpen) 2.dp else 16.dp)
                        .testTag("callerAvatar")
                        .then(
                            if (actions != null && contactId != null) {
                                Modifier
                                    .clip(CircleShape)
                                    .clickable {
                                        haptics.click()
                                        onOpenContactCard(contactId)
                                    }
                            } else {
                                Modifier
                            },
                        ),
                )
                Text(
                    text = callerName ?: number
                        ?: stringResource(R.string.incall_unknown_caller),
                    style = if (keypadOpen) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center,
                    maxLines = if (keypadOpen) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis,
                )
                if (callerName != null && number != null && callerName != number) {
                    Text(number, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                }
                Text(
                    text = when (call?.status) {
                        CallStatus.RINGING -> stringResource(R.string.incall_state_ringing)
                        CallStatus.DIALING -> stringResource(R.string.incall_state_dialing)
                        CallStatus.HOLDING -> stringResource(R.string.incall_state_holding)
                        CallStatus.DISCONNECTED, CallStatus.DISCONNECTING ->
                            stringResource(R.string.incall_state_ended)
                        else -> uiState.elapsed.orEmpty()
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                uiState.simLabel?.let { sim ->
                    Text(
                        text = stringResource(R.string.incall_sim, sim),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (call?.viaArkCall == true) {
                    Text(
                        text = stringResource(R.string.incall_ark_call),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (call?.status == CallStatus.RINGING) {
                    if (!uiState.knownCaller && callerName == null) {
                        Text(
                            text = stringResource(R.string.incall_unknown_number),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (customised) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    uiState.lastCalledMillis?.let { lastCalled ->
                        Text(
                            text = stringResource(
                                R.string.incall_last_called,
                                DateUtils.getRelativeTimeSpanString(lastCalled),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
            if (keypadOpen && actions != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val scroll = rememberScrollState()
                    LaunchedEffect(uiState.dtmfDigits) { scroll.scrollTo(0) }
                    Text(
                        text = uiState.dtmfDigits,
                        maxLines = 1,
                        softWrap = false,
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().testTag("dtmfDigits")
                            .horizontalScroll(scroll, reverseScrolling = true),
                    )
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.05f))) {
                        DialpadGrid(onKey = actions::onDtmf, compact = true)
                    }
                }
            }
            if (ringing) IncomingExtras(actions, customised)
        }
    }) {
        if (ringing) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                CallButton(Icons.Filled.CallEnd, R.string.incall_decline, CallDeclineRed, actions, customised) {
                    haptics.reject()
                    onReject()
                }
                CallButton(Icons.Filled.Call, R.string.incall_answer, CallGreen, actions, customised) {
                    haptics.confirm()
                    onAnswer()
                }
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (keypadOpen) 0.dp else 24.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Toggle(if (uiState.muted) Icons.Filled.MicOff else Icons.Filled.Mic,
                        R.string.incall_mute, uiState.muted, actions, customised) { onToggleMute() }
                    Toggle(Icons.Filled.VolumeUp, R.string.incall_speaker, uiState.speakerOn, actions, customised) { onToggleSpeaker() }
                    Toggle(Icons.Filled.Pause, R.string.incall_hold, call?.status == CallStatus.HOLDING,
                        actions, customised, enabled = call?.viaArkCall != true) { onToggleHold() }
                    Toggle(Icons.Filled.Dialpad, R.string.incall_keypad, keypadOpen, actions, customised) { onToggleKeypad() }
                }
                CallButton(Icons.Filled.CallEnd, R.string.incall_end_call, CallDeclineRed, actions, customised, keypadOpen) {
                    haptics.reject()
                    onHangUp()
                }
            }
        }
    }
}

/** Measure the actual translated content, including wrapped rows. When it
 * fits, SpaceBetween gets the same height as in the original call screen.
 * Otherwise reclaim the margins and scroll only the part above the controls. */
@Composable
private fun CallLayout(ringing: Boolean, keypad: Boolean, body: @Composable () -> Unit, controls: @Composable () -> Unit) {
    Layout(
        modifier = Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = if (keypad) 8.dp else 24.dp),
        content = { body(); controls() },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val loose = constraints.copy(minHeight = 0, minWidth = 0)
        val buttons = children[1].measure(loose)
        val inset = (if (keypad) 8.dp else 24.dp).roundToPx()
        val bottom = inset + if (keypad) 0 else 72.dp.roundToPx()
        val gap = if (ringing) 24.dp.roundToPx() else 0
        val available = height - buttons.height
        val preferred = available - inset - bottom - gap
        val edge = 6.dp.roundToPx()
        val limit = (available - 3 * edge).coerceAtLeast(0)
        val content = children[0].measure(loose.copy(
            minHeight = preferred.coerceIn(0, limit), maxHeight = limit,
        ))
        val fits = content.height <= preferred
        layout(width, height) {
            content.placeRelative(0, if (fits) inset else edge)
            buttons.placeRelative((width - buttons.width) / 2, available - if (fits) bottom else edge)
        }
    }
}

@Composable
private fun CallButton(icon: ImageVector, label: Int, color: Color, actions: InCallActions?,
                       customised: Boolean, compact: Boolean = false, press: InCallActions.() -> Unit) {
    val modifier = Modifier.size(if (compact) 56.dp else 72.dp)
        .then(if (customised) Modifier.border(2.dp, LocalContentColor.current, CircleShape) else Modifier)
    val symbol: @Composable () -> Unit = { Icon(icon, stringResource(label), tint = Color.White) }
    if (actions == null) {
        Box(modifier.background(color, CircleShape), contentAlignment = Alignment.Center) { symbol() }
    } else {
        FloatingActionButton(
            onClick = { actions.press() }, modifier = modifier, shape = CircleShape,
            containerColor = color, contentColor = Color.White, content = symbol,
        )
    }
}

@Composable
private fun Toggle(icon: ImageVector, label: Int, selected: Boolean, actions: InCallActions?,
                   customised: Boolean, enabled: Boolean = true, press: InCallActions.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val haptics = rememberHaptics()
    val scheme = if (customised) lookToggleColors(colors) else IconButtonDefaults.filledIconToggleButtonColors()
    val modifier = if (customised) Modifier.border(1.dp, colors.onSurface, CircleShape) else Modifier
    if (actions == null) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Box(modifier.size(40.dp).background(scheme.containerColor, CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, stringResource(label), tint = scheme.contentColor)
            }
        }
    } else {
        FilledIconToggleButton(
            checked = selected, enabled = enabled, modifier = modifier, colors = scheme,
            onCheckedChange = {
                if (enabled) {
                    haptics.click()
                    actions.press()
                }
            },
        ) { Icon(icon, stringResource(label)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IncomingExtras(actions: InCallActions?, customised: Boolean) {
    val haptics = rememberHaptics()
    var showReplies by remember { mutableStateOf(false) }
    if (showReplies && actions != null) {
        val replies = listOf(
            stringResource(R.string.incall_reject_reply_1),
            stringResource(R.string.incall_reject_reply_2),
            stringResource(R.string.incall_reject_reply_3),
        )
        AlertDialog(
            onDismissRequest = { showReplies = false },
            title = { Text(stringResource(R.string.incall_reject_message_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    replies.forEach { reply ->
                        ListItem(
                            modifier = Modifier.clickableListItem {
                                showReplies = false
                                actions.onRejectWithMessage(reply)
                            },
                            headlineContent = { Text(reply) },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showReplies = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        ExtraButton(Icons.Filled.NotificationsOff, R.string.incall_silence, actions, customised) {
            haptics.click()
            if (DIAG) record(E.ring_silence_button)
            Log.i("ArkPhone", "Ring silence source=button")
            onSilence()
        }
        ExtraButton(Icons.AutoMirrored.Outlined.Message, R.string.incall_reject_message, actions, customised) {
            haptics.click()
            showReplies = true
        }
    }
}

@Composable
private fun ExtraButton(icon: ImageVector, label: Int, actions: InCallActions?, customised: Boolean,
                        press: InCallActions.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scheme = if (customised) ButtonDefaults.filledTonalButtonColors(
        containerColor = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
    ) else ButtonDefaults.filledTonalButtonColors()
    val shape = ButtonDefaults.filledTonalShape
    val modifier = if (customised) Modifier.border(1.dp, colors.onSurface, shape) else Modifier
    val content: @Composable () -> Unit = {
        Icon(icon, null)
        Text(stringResource(label), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge)
    }
    if (actions == null) {
        Row(
            modifier.heightIn(min = 48.dp).background(scheme.containerColor, shape).padding(ButtonDefaults.ContentPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) { CompositionLocalProvider(LocalContentColor provides scheme.contentColor) { content() } }
    } else {
        FilledTonalButton(onClick = { actions.press() }, colors = scheme, modifier = modifier) { content() }
    }
}
