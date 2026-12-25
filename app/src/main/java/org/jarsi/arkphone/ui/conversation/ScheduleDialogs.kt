package org.jarsi.arkphone.ui.conversation

import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import java.time.*
import java.time.format.DateTimeFormatter
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.ScheduleState.*
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.ui.messages.rememberMessageTimes

@Composable
private fun dateLabel(at: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val date = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()
    val skeleton = if (date.year == LocalDate.now().year) "EMMMd" else "yEMMMd"
    val formatter = remember(locale, skeleton) {
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
    }
    return formatter.format(date)
}

@Composable
internal fun ScheduledBubble(row: ScheduledSms, time: String, exact: Boolean, enabled: Boolean, click: () -> Unit) {
    val label = when (row.state) {
        CLAIMED, SUBMITTED -> stringResource(R.string.message_status_sending)
        FAILED, OVERDUE -> stringResource(R.string.schedule_not_sent)
        UNKNOWN -> stringResource(R.string.schedule_unknown)
        RESTORED -> stringResource(R.string.schedule_restore)
        PENDING -> if (!exact) stringResource(R.string.schedule_access)
            else stringResource(R.string.schedule_sends, dateLabel(row.dueAt) + " " + time)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = if (row.state == PENDING || row.busy) MaterialTheme.colorScheme.tertiaryContainer
                else MaterialTheme.colorScheme.errorContainer,
            modifier = Modifier.widthIn(max = 320.dp).clickable(enabled && !row.busy) { click() }
                .semantics(mergeDescendants = true) {},
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(row.body)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Schedule, null, Modifier.size(16.dp))
                    Text(label, Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
internal fun ScheduleDialogs(
    composer: MessageComposer,
    create: Boolean,
    selected: ScheduledSms?,
    fromTemplate: Boolean = false,
    close: () -> Unit,
) {
    val editor = composer.draft
    val error = composer.error ?: R.string.draft_error.takeIf { editor.error }
    if (error != null) {
        val clear = { composer.error = null; editor.error = false }
        AlertDialog(onDismissRequest = clear, text = { Text(stringResource(error)) },
            confirmButton = { TextButton(clear) { Text(stringResource(R.string.common_ok)) } })
    }
    editor.conflict?.let { other ->
        AlertDialog(
            onDismissRequest = { editor.chooseAlternative(false) },
            title = { Text(stringResource(R.string.draft_conflict)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.draft_label), style = MaterialTheme.typography.labelLarge)
                Text(editor.value.text)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                if (other.unsent) Text(stringResource(R.string.incall_reject_message_failed))
                Text(other.text)
            } },
            confirmButton = {
                TextButton({ editor.chooseAlternative(true) }) {
                    Text(stringResource(when {
                        other.unsent -> R.string.draft_unsent
                        fromTemplate -> R.string.template_replace
                        else -> R.string.draft_shared
                    }))
                }
            },
            dismissButton = { TextButton({ editor.chooseAlternative(false) }) { Text(stringResource(R.string.draft_keep)) } },
        )
        return
    }
    val row = selected ?: composer.editRequest
    if (!create && row == null) return
    val dismiss = { composer.editRequest = null; close() }
    if (row != null && (row.busy || row !in composer.schedules)) {
        LaunchedEffect(row) { dismiss() }
        return
    }
    key(row?.id, row?.revision) {
        var editing by rememberSaveable { mutableStateOf(create || composer.editRequest != null) }
        var confirmRestored by rememberSaveable { mutableStateOf(false) }
        if (row != null && !editing && !confirmRestored) {
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text(stringResource(if (row.state == UNKNOWN) R.string.schedule_unknown else R.string.schedule_message)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(row.body)
                        TextButton({
                            if (row.state == RESTORED) confirmRestored = true
                            else { composer.sendNow(row); dismiss() }
                        }) { Text(stringResource(if (row.state == UNKNOWN) R.string.schedule_again else R.string.schedule_now)) }
                        if (row.state != UNKNOWN) {
                            TextButton({ editing = true }) { Text(stringResource(R.string.schedule_edit)) }
                        }
                        TextButton({ composer.cancel(row); dismiss() }) { Text(stringResource(R.string.schedule_cancel)) }
                    }
                },
                confirmButton = {},
            )
        } else if (editing && !composer.exact) {
            ExactAlarmAccess(composer, dismiss)
        } else if (editor.ready) {
            ScheduleForm(composer, row, confirmRestored, dismiss)
        }
    }
}

@Composable
private fun ExactAlarmAccess(composer: MessageComposer, dismiss: () -> Unit) {
    val context = LocalContext.current
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        composer.resume()
        if (!composer.exact) dismiss()
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.schedule_message)) },
        text = { Text(stringResource(R.string.schedule_access)) },
        confirmButton = {
            TextButton({
                if (Build.VERSION.SDK_INT >= 31) {
                    runCatching {
                        settings.launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            ("package:" + context.packageName).toUri()))
                    }.onFailure { dismiss(); composer.error = R.string.action_unavailable }
                }
            }) { Text(stringResource(R.string.schedule_open)) }
        },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

// Material dates are UTC calendar days. Apply the local zone only after combining day and clock.
// Reject missing spring hours. For a repeated hour take the first still-future occurrence.
internal fun scheduledInstant(day: Long, hour: Int, minute: Int, zone: ZoneId, now: Long): Long? {
    val local = LocalDate.ofEpochDay(day).atTime(hour, minute)
    return zone.rules.getValidOffsets(local).map { local.toInstant(it).toEpochMilli() }
        .firstOrNull { it > now }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScheduleForm(composer: MessageComposer, old: ScheduledSms?, sendNow: Boolean, dismiss: () -> Unit) {
    val initial = remember { Instant.ofEpochMilli(old?.dueAt ?: (System.currentTimeMillis() + 3_600_000))
        .atZone(ZoneId.systemDefault()) }
    var day by rememberSaveable { mutableLongStateOf(initial.toLocalDate().toEpochDay()) }
    var hour by rememberSaveable { mutableIntStateOf(initial.hour) }
    var minute by rememberSaveable { mutableIntStateOf(initial.minute) }
    var text by rememberSaveable { mutableStateOf(old?.body ?: composer.draft.value.text) }
    var step by rememberSaveable { mutableIntStateOf(if (old == null) 1 else 0) }
    var invalid by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf<List<SimCard>?>(null) }
    var sim by rememberSaveable { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        val (active, initialSim) = composer.choices(old)
        choices = active
        if (sim == null || active.none { it.subscriptionId == sim }) sim = initialSim
    }
    if (step == 1) {
        val date = rememberDatePickerState(initialSelectedDateMillis = day * 86_400_000L)
        DatePickerDialog(
            onDismissRequest = dismiss,
            confirmButton = {
                TextButton({
                    date.selectedDateMillis?.let { day = Math.floorDiv(it, 86_400_000L); step = 2 }
                }, enabled = date.selectedDateMillis != null) { Text(stringResource(R.string.schedule_time)) }
            },
            dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.common_cancel)) } },
        ) { DatePicker(date) }
    } else if (step == 2) {
        val time = rememberTimePickerState(hour, minute, DateFormat.is24HourFormat(LocalContext.current))
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.schedule_time)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                TimePicker(time)
                if (invalid) Text(stringResource(R.string.schedule_past), color = MaterialTheme.colorScheme.error)
            } },
            confirmButton = { TextButton({
                hour = time.hour
                minute = time.minute
                invalid = scheduledInstant(day, hour, minute, ZoneId.systemDefault(), System.currentTimeMillis()) == null
                if (!invalid) step = 0
            }) { Text(stringResource(R.string.common_ok)) } },
            dismissButton = { TextButton({ invalid = false; step = 1 }) { Text(stringResource(R.string.settings_back)) } },
        )
    } else {
        val enabled = choices?.any { it.subscriptionId == sim } == true && !composer.draft.busy && text.isNotBlank()
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(stringResource(if (sendNow) R.string.schedule_restore else R.string.schedule_message)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (old != null && !sendNow) {
                        OutlinedTextField(text, { text = it }, maxLines = 5, keyboardOptions =
                            KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
                    } else Text(text)
                    if (!sendNow) {
                        val at = LocalDate.ofEpochDay(day).atTime(hour, minute)
                            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                        val label = dateLabel(at) + " " + rememberMessageTimes().time(at)
                        TextButton({ invalid = false; step = 1 }) { Text(stringResource(R.string.schedule_sends, label)) }
                        if (invalid) Text(stringResource(R.string.schedule_past), color = MaterialTheme.colorScheme.error)
                    }
                    choices?.let { cards ->
                        if (cards.isEmpty()) Text(stringResource(R.string.sim_empty))
                        else if (old != null || cards.size > 1) Text(stringResource(R.string.schedule_sim))
                        cards.forEach { card ->
                            Row(Modifier.fillMaxWidth().selectable(
                                selected = sim == card.subscriptionId,
                                role = androidx.compose.ui.semantics.Role.RadioButton,
                                onClick = { sim = card.subscriptionId },
                            ).heightIn(min = 48.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(sim == card.subscriptionId, null)
                                Text(listOfNotNull(stringResource(R.string.sim_slot_physical, card.slotIndex + 1),
                                    card.displayName ?: card.carrierName).joinToString(" · "))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton({
                    val subscription = sim ?: return@TextButton
                    if (sendNow && old != null) {
                        composer.sendNow(old, subscription)
                        dismiss()
                    } else {
                        val at = scheduledInstant(day, hour, minute, ZoneId.systemDefault(), System.currentTimeMillis())
                        if (at == null) invalid = true else composer.schedule(old, text, at, subscription, dismiss)
                    }
                }, enabled = enabled) {
                    Text(stringResource(if (sendNow) R.string.schedule_now else R.string.schedule_confirm))
                }
            },
            dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}
