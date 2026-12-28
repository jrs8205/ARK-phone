package org.jarsi.arkphone.ui.conversation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.provider.MediaStore
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.MessageTemplate
import org.jarsi.arkphone.ui.components.MessageTemplatePicker
import org.jarsi.arkphone.data.model.Message
import org.jarsi.arkphone.data.model.MessageStatus
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.messaging.messageText
import org.jarsi.arkphone.util.isContactNumber
import org.jarsi.arkphone.ui.components.ContactAvatar
import org.jarsi.arkphone.ui.components.ContactMenuItems
import org.jarsi.arkphone.ui.components.SelectionTopBar
import org.jarsi.arkphone.ui.messages.rememberMessageTimes
import org.jarsi.arkphone.ui.theme.callIconTint

@Composable
fun ConversationScreen(
    viewModel: ConversationViewModel,
    onBack: () -> Unit,
    onCall: (String) -> Unit,
    onOpenContact: (Long) -> Unit,
    onRetryDownload: (Long) -> Unit = {},
    templates: List<MessageTemplate> = emptyList(),
    fromTemplate: Boolean = false,
) {
    val composer = requireNotNull(viewModel.composer)
    var schedule by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<ScheduledSms?>(null) }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.refreshContact()
        onPauseOrDispose { composer.draft.flush() }
    }
    val context = LocalContext.current
    LaunchedEffect(uiState.messages.size, uiState.messages.lastOrNull()?.id) {
        if (uiState.messages.isNotEmpty()) viewModel.onMessagesViewed()
    }
    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri -> uri?.let(viewModel::onAttachImage) }
    val capture = rememberLauncherForActivityResult(CapturePhoto, viewModel::captureResult)
    val scope = rememberCoroutineScope()
    var hasCamera by remember { mutableStateOf(false) }
    LifecycleResumeEffect(context) {
        hasCamera = Intent(MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(context.packageManager) != null
        onPauseOrDispose { }
    }
    SimPicker(composer.sims)
    ScheduleDialogs(composer, schedule, selected, fromTemplate) {
        schedule = false
        selected = null
    }
    val scheduled = composer.schedules
    val linked = scheduled.filter { it.providerId != null }.associateBy { it.providerId }
    // The title can fall back to a message sender when the thread lookup is empty.
    // Only the composer has a confirmed scheduling recipient.
    val scheduleEligible = composer.draft.ready && composer.eligible &&
        uiState.address != null && uiState.attachedImageUri == null
    ConversationContent(
        uiState = uiState.copy(messages = uiState.messages.filterNot { message ->
            val owner = linked[message.id]
            !message.isMms && !message.incoming && owner != null && message.body == owner.body &&
                message.subscriptionId == owner.subscriptionId
        }),
        editor = composer.draft,
        templates = templates,
        scheduled = scheduled,
        exact = composer.exact,
        onScheduledClick = { selected = it },
        scheduleEligible = scheduleEligible,
        onSchedule = {
            if (scheduleEligible) schedule = true
            else Toast.makeText(context, R.string.schedule_only_text, Toast.LENGTH_SHORT).show()
        },
        onBack = onBack,
        onCall = { uiState.address?.let(onCall) },
        onOpenContact = { uiState.contactId?.let(onOpenContact) },
        onToggleBlocked = viewModel::onToggleBlocked,
        onDeleteConversation = { viewModel.onDeleteConversation(onBack) },
        checkSchedulesOnDelete = viewModel::hasSchedulesForDeletion,
        onSendText = viewModel::onSendText,
        onRetry = viewModel::onRetry,
        onRetryDownload = onRetryDownload,
        sims = composer.sims.cards,
        selectedSim = composer.sims.selected,
        onChooseSim = { composer.sims.prompt = composer.sims::choose },
        onTakePhoto = if (!hasCamera) null else ({
            scope.launch {
                val uri = viewModel.beginCapture()
                if (uri == null) {
                    Toast.makeText(context, R.string.action_unavailable, Toast.LENGTH_SHORT).show()
                } else try {
                    capture.launch(uri)
                } catch (_: RuntimeException) {
                    viewModel.captureResult(false)
                    Toast.makeText(context, R.string.action_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        }),
        onPickImage = {
            imagePicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        },
        onRemoveAttachment = { viewModel.onAttachImage(null) },
        onToggleMessageSelection = viewModel::onToggleMessageSelection,
        onClearSelection = viewModel::onClearSelection,
        onDeleteSelected = viewModel::onDeleteSelected,
        onShareSelected = {
            viewModel.onShareSelected { intent ->
                context.startActivity(Intent.createChooser(intent, null))
            }
        },
        onCallNumber = onCall,
        onOpenLink = { url ->
            val action =
                if (url.startsWith("mailto:")) Intent.ACTION_SENDTO else Intent.ACTION_VIEW
            runCatching { context.startActivity(Intent(action, url.toUri())) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationContent(
    uiState: ConversationUiState,
    onBack: () -> Unit,
    onCall: () -> Unit,
    onOpenContact: () -> Unit,
    onToggleBlocked: () -> Unit,
    onDeleteConversation: () -> Unit,
    onSendText: (String) -> Unit = {},
    onRetry: (Message) -> Unit = {},
    onRetryDownload: (Long) -> Unit = {},
    onPickImage: () -> Unit = {},
    onRemoveAttachment: () -> Unit = {},
    onToggleMessageSelection: (Message) -> Unit = {},
    onClearSelection: () -> Unit = {},
    onDeleteSelected: () -> Unit = {},
    onShareSelected: () -> Unit = {},
    onCallNumber: (String) -> Unit = {},
    onOpenLink: (String) -> Unit = {},
    initialComposerText: String = "",
    editor: DraftEditor? = null,
    scheduled: List<ScheduledSms> = emptyList(),
    exact: Boolean = true,
    onScheduledClick: (ScheduledSms) -> Unit = {},
    scheduleEligible: Boolean = false,
    onSchedule: () -> Unit = {},
    checkSchedulesOnDelete: suspend () -> Boolean = { false },
    sims: List<SimCard> = emptyList(),
    selectedSim: Int? = null,
    onChooseSim: () -> Unit = {},
    onTakePhoto: (() -> Unit)? = null,
    templates: List<MessageTemplate> = emptyList(),
) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmBulkDelete by remember { mutableStateOf(false) }
    var viewerImageUri by remember { mutableStateOf<String?>(null) }
    var linkDialogNumber by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val times = rememberMessageTimes()
    val rows = uiState.rows
    LaunchedEffect(rows.size, scheduled.size) {
        val total = rows.size + scheduled.size
        if (total > 0) listState.scrollToItem(total - 1)
    }
    BackHandler(enabled = uiState.selectionActive) { onClearSelection() }
    // Scaffold measures its two bars independently. Keep the composer below the actual toolbar.
    var topBarHeight by remember { mutableIntStateOf(0) }
    Scaffold(
        topBar = {
            Box(Modifier.onSizeChanged { topBarHeight = it.height }) {
                if (uiState.selectionActive) {
                    SelectionTopBar(
                        count = uiState.selectedMessageKeys.size,
                        onClose = onClearSelection,
                        compactCountWhenNeeded = true,
                    ) {
                        val text = remember(uiState.messages, uiState.selectedMessageKeys) {
                            messageText(uiState.selectedMessages)
                        }
                        if (text != null) {
                            CopySelectionButton(text, onClearSelection)
                        }
                        IconButton(onClick = onShareSelected) {
                            Icon(
                                Icons.Filled.Share,
                                contentDescription = stringResource(R.string.selection_share),
                            )
                        }
                        IconButton(onClick = { confirmBulkDelete = true }) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = stringResource(R.string.common_delete),
                            )
                        }
                    }
                } else {
                    ConversationTopBar(
                        uiState = uiState,
                        menuOpen = menuOpen,
                        onMenuOpenChange = { menuOpen = it },
                        onBack = onBack,
                        onCall = onCall,
                        onOpenContact = onOpenContact,
                        onToggleBlocked = onToggleBlocked,
                        onDeleteConversation = { confirmDelete = true },
                    )
                }
            }
        },
        bottomBar = {
            ComposerRow(
                topBarHeight = with(LocalDensity.current) { topBarHeight.toDp() },
                enabledForThread = (uiState.address != null || uiState.isGroup) && uiState.canSend,
                attachedImageUri = uiState.attachedImageUri,
                onSendText = onSendText,
                onPickImage = onPickImage,
                onRemoveAttachment = onRemoveAttachment,
                initialText = initialComposerText,
                onTakePhoto = onTakePhoto,
                templates = templates,
                options = { text ->
                    ComposerOptions(sims, selectedSim, onChooseSim,
                        text.takeIf { uiState.address != null && !uiState.isGroup && uiState.attachedImageUri == null })
                },
                editor = editor,
                scheduleEligible = scheduleEligible,
                onSchedule = onSchedule,
            )
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            items(
                rows,
                key = { row ->
                    when (row) {
                        is ConversationRow.DaySeparator -> "day-${row.epochMillis}"
                        // Ids overlap between the sms and mms tables, so the
                        // key needs the table side to stay unique.
                        is ConversationRow.MessageRow ->
                            "msg-${if (row.message.isMms) "mms" else "sms"}-${row.message.id}"
                    }
                },
            ) { row ->
                when (row) {
                    is ConversationRow.DaySeparator -> DaySeparatorRow(row.epochMillis)
                    is ConversationRow.MessageRow -> MessageBubble(
                        message = row.message,
                        time = times.time(row.message.timestampMillis),
                        onRetry = onRetry,
                        selectionActive = uiState.selectionActive,
                        selected = row.message.selectionKey in uiState.selectedMessageKeys,
                        onToggle = onToggleMessageSelection,
                        onRetryDownload = onRetryDownload,
                        onOpenImage = { viewerImageUri = it },
                        onLinkTap = { url ->
                            if (url.startsWith("tel:")) {
                                linkDialogNumber = url.removePrefix("tel:")
                            } else {
                                onOpenLink(url)
                            }
                        },
                    )
                }
            }
            items(scheduled, key = { "schedule-${it.id}" }) { sms ->
                ScheduledBubble(sms, times.time(sms.dueAt), exact, !uiState.selectionActive) { onScheduledClick(sms) }
            }
        }
    }
    viewerImageUri?.let { imageUri ->
        Dialog(onDismissRequest = { viewerImageUri = null }) {
            AsyncImage(
                model = imageUri,
                contentDescription = null,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewerImageUri = null }
                    .testTag("mms_image_viewer"),
            )
        }
    }
    linkDialogNumber?.let { number ->
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { linkDialogNumber = null },
            title = { Text(number) },
            confirmButton = {
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(number))
                        linkDialogNumber = null
                    },
                ) { Text(stringResource(R.string.message_link_copy)) }
                TextButton(
                    onClick = {
                        onCallNumber(number)
                        linkDialogNumber = null
                    },
                ) { Text(stringResource(R.string.message_link_call)) }
            },
            dismissButton = {
                TextButton(onClick = { linkDialogNumber = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
    if (confirmBulkDelete) {
        val count = uiState.selectedMessageKeys.size
        AlertDialog(
            onDismissRequest = { confirmBulkDelete = false },
            title = {
                Text(pluralStringResource(R.plurals.messages_delete_confirm_title, count, count))
            },
            text = {
                Text(pluralStringResource(R.plurals.messages_delete_confirm_text, count, count))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmBulkDelete = false
                        onDeleteSelected()
                    },
                ) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmBulkDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
    if (confirmDelete) {
        var hasSchedules by remember { mutableStateOf<Boolean?>(null) }
        LaunchedEffect(scheduled.isNotEmpty(), uiState.loading) {
            hasSchedules = scheduled.isNotEmpty() || checkSchedulesOnDelete()
        }
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.conversation_delete_confirm_title)) },
            text = {
                val message = stringResource(R.string.conversation_delete_confirm_text)
                Text(if (hasSchedules != true) message else message + "\n" + stringResource(R.string.schedule_delete_warning))
            },
            confirmButton = {
                TextButton(
                    enabled = hasSchedules != null,
                    onClick = {
                        confirmDelete = false
                        onDeleteConversation()
                    },
                ) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun CopySelectionButton(text: String, onCopied: () -> Unit) {
    val context = LocalContext.current
    IconButton(onClick = {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@IconButton
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("", text))
        } catch (_: RuntimeException) {
            // A large selection can exceed the clipboard transaction limit. Keep it selected.
            return@IconButton
        }
        onCopied()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, R.string.text_copied, Toast.LENGTH_SHORT).show()
        }
    }) {
        Icon(Icons.Filled.ContentCopy, contentDescription = stringResource(R.string.message_link_copy))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationTopBar(
    uiState: ConversationUiState,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    onBack: () -> Unit,
    onCall: () -> Unit,
    onOpenContact: () -> Unit,
    onToggleBlocked: () -> Unit,
    onDeleteConversation: () -> Unit,
) {
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.settings_back),
                )
            }
        },
        title = {
            BoxWithConstraints {
                // Leave at least 64 scaled dp for the name after the avatar and its gap.
                val avatar = maxWidth >= 48.dp + 64.dp * LocalDensity.current.fontScale
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = if (uiState.contactId != null) Modifier.clickable(onClick = onOpenContact) else Modifier,
                ) {
                    if (avatar) {
                        ContactAvatar(
                            displayName = uiState.title.ifBlank { null },
                            photoUri = uiState.photoUri,
                            size = 36.dp,
                            modifier = Modifier.testTag("conversation_avatar"),
                        )
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(
                        text = uiState.title.ifBlank { stringResource(R.string.call_log_unknown_caller) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        actions = {
            if (isContactNumber(uiState.address)) {
                IconButton(onClick = onCall, modifier = Modifier.size(48.dp)) {
                    Icon(
                        Icons.Filled.Call,
                        tint = callIconTint(MaterialTheme.colorScheme.surface),
                        contentDescription = stringResource(R.string.conversation_call),
                    )
                }
            }
            IconButton(onClick = onDeleteConversation, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.conversation_delete))
            }
            IconButton(onClick = { onMenuOpenChange(true) }, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.conversation_menu),
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { onMenuOpenChange(false) }) {
                if (uiState.address != null) {
                    val clipboard = LocalClipboardManager.current
                    val context = LocalContext.current
                    val copiedText = stringResource(R.string.number_copied)
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.conversation_copy_number)) },
                        onClick = {
                            onMenuOpenChange(false)
                            clipboard.setText(AnnotatedString(uiState.address))
                            Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                        },
                    )
                }
                if (!uiState.isGroup && !uiState.contactPending) {
                    ContactMenuItems(uiState.address, uiState.contactId, uiState.lookupKey) { onMenuOpenChange(false) }
                }
                if (uiState.address != null && uiState.canBlock) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (uiState.blocked) {
                                        R.string.detail_unblock
                                    } else {
                                        R.string.detail_block
                                    },
                                ),
                            )
                        },
                        onClick = {
                            onMenuOpenChange(false)
                            onToggleBlocked()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.conversation_delete)) },
                    onClick = {
                        onMenuOpenChange(false)
                        onDeleteConversation()
                    },
                )
            }
        },
    )
}

internal val ComposerAttachIcon get() = Icons.Filled.AddPhotoAlternate
private val ComposerButtonSize = 48.dp
private val SendGap = 8.dp

private data class TemplatePickerSession(val field: TextFieldValue, val keyboardVisible: Boolean)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComposerRow(
    topBarHeight: Dp,
    enabledForThread: Boolean,
    attachedImageUri: String?,
    onSendText: (String) -> Unit,
    onPickImage: () -> Unit,
    onRemoveAttachment: () -> Unit,
    onTakePhoto: (() -> Unit)?,
    templates: List<MessageTemplate>,
    options: @Composable (String) -> Unit,
    initialText: String = "",
    editor: DraftEditor?,
    scheduleEligible: Boolean,
    onSchedule: () -> Unit,
) {
    var local by remember { mutableStateOf(TextFieldValue(initialText, TextRange(initialText.length))) }
    val field = editor?.value ?: local
    val enabled = enabledForThread && (editor == null || (editor.ready && editor.conflict == null))
    val canInsert = enabled && templates.isNotEmpty() && editor?.busy != true
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var rowFocused by remember(canInsert) { mutableStateOf(false) }
    var enteringRow by remember(canInsert) { mutableStateOf(false) }
    val showTemplates = canInsert && (focused || rowFocused)
    // The sheet has its own window. Losing field focus must not dismiss it.
    var picker by remember(editor, canInsert) { mutableStateOf<TemplatePickerSession?>(null) }
    var returning by remember(editor, canInsert) { mutableStateOf<TemplatePickerSession?>(null) }

    fun change(next: TextFieldValue) {
        if (editor == null) local = next else editor.change(next)
    }

    fun insert(text: String, current: TextFieldValue) {
        if (editor?.busy == true) return
        val position = current.selection.max
        val insertion = if (position > 0 && !current.text[position - 1].isWhitespace()) " $text" else text
        change(TextFieldValue(current.text.replaceRange(position, position, insertion),
            TextRange(position + insertion.length)))
    }

    picker?.let { session ->
        fun close(text: String?) {
            if (picker !== session) return
            picker = null
            val current = editor?.value ?: local
            // A refresh from another activity must never be overwritten by the old draft.
            if (current.text != session.field.text || editor?.busy == true) return
            if (text != null) insert(text, session.field)
            else if (current.selection != session.field.selection) change(current.copy(selection = session.field.selection))
            returning = session
        }
        MessageTemplatePicker(templates, onDismiss = { close(null) }, choose = ::close)
    }
    val restore = returning
    if (restore != null && LocalWindowInfo.current.isWindowFocused) {
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(restore) {
            returning = null
            focus.requestFocus()
            if (restore.keyboardVisible) keyboard?.show()
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        if (attachedImageUri == null) {
            options(field.text)
        } else {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // With a short viewport put the thumbnail beside the SIM choice.
                // Otherwise leave room for the full preview, SIM, chips and at least one line.
                if (showTemplates && maxHeight - topBarHeight < 288.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AttachmentPreview(attachedImageUri, onRemoveAttachment, compact = true)
                        options(field.text)
                    }
                } else {
                    Column {
                        AttachmentPreview(attachedImageUri, onRemoveAttachment, compact = false)
                        options(field.text)
                    }
                }
            }
        }
        if (showTemplates) {
            val imeVisible = WindowInsets.isImeVisible
            MessageTemplateRow(templates,
                enterFromField = enteringRow,
                onEntryHandled = { enteringRow = false },
                onRowFocus = { rowFocused = it },
                openPicker = { picker = TemplatePickerSession(editor?.value ?: local, imeVisible) },
                insert = {
                    insert(it, editor?.value ?: local)
                    if (rowFocused) focus.requestFocus()
                })
        }
        val hasText = field.text.isNotBlank()
        val showClock = scheduleEligible && hasText
        val canSend = enabled && editor?.busy != true && (hasText || attachedImageUri != null)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Give the editor a whole line if the buttons would squeeze it.
            // Keep the same field in composition when the clock appears.
            val buttonsWidth = ComposerButtonSize * 2 + if (showClock) ComposerButtonSize else SendGap
            val inline = maxWidth - buttonsWidth >= 144.dp
            val inputWidth = if (inline) maxWidth - buttonsWidth else maxWidth
            // The column has already measured the SIM, attachment, chips and IME padding.
            // Let the field scroll internally before it can push the controls off screen.
            val inputLimit = if (showTemplates) {
                (maxHeight - topBarHeight - if (inline) 0.dp else ComposerButtonSize).coerceAtLeast(56.dp)
            } else Dp.Unspecified
            FlowRow(
                horizontalArrangement = Arrangement.End,
                itemVerticalAlignment = Alignment.Bottom,
            ) {
                if (inline) AttachButton(enabled, onPickImage, onTakePhoto)
                OutlinedTextField(
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    value = field,
                    onValueChange = ::change,
                    enabled = enabled,
                    placeholder = { Text(stringResource(R.string.message_compose_hint)) },
                    shape = RoundedCornerShape(24.dp),
                    maxLines = 5,
                    modifier = Modifier.width(inputWidth).heightIn(max = inputLimit).focusRequester(focus)
                        .onPreviewKeyEvent {
                            // A multiline field would otherwise insert a tab. Leave cursor keys alone.
                            if (showTemplates && it.type == KeyEventType.KeyDown && it.key == Key.Tab &&
                                it.nativeKeyEvent.hasNoModifiers()) {
                                enteringRow = true
                                true
                            } else false
                        }
                        .onFocusChanged { focused = it.isFocused }.testTag("composer_input"),
                )
                if (!inline) AttachButton(enabled, onPickImage, onTakePhoto)
                ComposerActions(showClock, canSend, onSchedule) {
                    onSendText(field.text)
                    if (editor == null) local = TextFieldValue()
                }
            }
        }
    }
}

@Composable
private fun AttachmentPreview(uri: String, onRemove: () -> Unit, compact: Boolean) {
    val size = if (compact) ComposerButtonSize else 96.dp
    Row(verticalAlignment = Alignment.CenterVertically) {
        AsyncImage(
            model = uri,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .padding(bottom = if (compact) 0.dp else 6.dp)
                .sizeIn(maxWidth = size, maxHeight = size)
                .clip(RoundedCornerShape(12.dp))
                .testTag("attachment_preview"),
        )
        IconButton(onClick = onRemove, modifier = Modifier.testTag("attachment_remove")) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.message_remove_attachment))
        }
    }
}

@Composable
private fun AttachButton(enabled: Boolean, onPickImage: () -> Unit, onTakePhoto: (() -> Unit)?) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { if (onTakePhoto == null) onPickImage() else open = true },
            enabled = enabled,
            modifier = Modifier.size(ComposerButtonSize).testTag("composer_attach"),
        ) {
            Icon(ComposerAttachIcon, contentDescription = stringResource(R.string.message_attach))
        }
        if (onTakePhoto != null) {
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.take_photo)) },
                    onClick = { open = false; onTakePhoto() })
                DropdownMenuItem(text = { Text(stringResource(R.string.choose_picture)) },
                    onClick = { open = false; onPickImage() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComposerActions(showClock: Boolean, canSend: Boolean, onSchedule: () -> Unit, onSend: () -> Unit) {
    val label = stringResource(R.string.schedule_message)
    Row {
        if (showClock) {
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                tooltip = { PlainTooltip { Text(label) } },
                state = rememberTooltipState(),
            ) {
                IconButton(onClick = onSchedule, enabled = canSend, modifier = Modifier.size(ComposerButtonSize)) {
                    Icon(Icons.Filled.Schedule, contentDescription = label)
                }
            }
        } else {
            Spacer(Modifier.width(SendGap))
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(ComposerButtonSize)
                .combinedClickable(
                    enabled = canSend,
                    role = androidx.compose.ui.semantics.Role.Button,
                    onLongClickLabel = label,
                    onLongClick = onSchedule,
                    onClick = onSend,
                ).testTag("composer_send"),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.Send,
                contentDescription = stringResource(R.string.message_send),
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (canSend) 1f else 0.38f),
            )
        }
    }
}

@Composable
private fun DaySeparatorRow(epochMillis: Long) {
    val context = LocalContext.current
    Text(
        text = DateUtils.formatDateTime(
            context,
            epochMillis,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL,
        ),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .testTag("day_separator"),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    message: Message,
    time: String,
    onRetry: (Message) -> Unit,
    selectionActive: Boolean = false,
    selected: Boolean = false,
    onToggle: (Message) -> Unit = {},
    onRetryDownload: (Long) -> Unit = {},
    onOpenImage: (String) -> Unit = {},
    onLinkTap: (String) -> Unit = {},
) {
    val incoming = message.incoming
    val failed = !incoming && message.status == MessageStatus.FAILED
    val bubbleClick: () -> Unit = when {
        selectionActive -> {
            { onToggle(message) }
        }
        message.pendingDownload -> {
            { onRetryDownload(message.id) }
        }
        // The retry path only exists for SMS rows.
        failed && !message.isMms -> {
            { onRetry(message) }
        }
        else -> {
            {}
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (selected) {
                    Modifier.background(
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f),
                    )
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectionActive) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggle(message) },
                modifier = Modifier
                    .padding(end = 8.dp)
                    .testTag("select_message"),
            )
        }
        if (!incoming) Spacer(Modifier.weight(0.2f))
        // Keep the text, clock, status and image actions on the same accessible node.
        val images = if (selectionActive) emptyList() else message.attachments
        val imageActions = images.mapIndexed { index, image ->
            CustomAccessibilityAction(stringResource(R.string.open_picture, index + 1)) {
                onOpenImage(image.partUri)
                true
            }
        }
        val currentOpen by rememberUpdatedState(onOpenImage)
        val currentToggle by rememberUpdatedState(onToggle)
        Column(
            modifier = Modifier
                .weight(0.8f)
                .wrapContentWidth(if (incoming) Alignment.Start else Alignment.End)
                .testTag(if (incoming) "bubble_in" else "bubble_out")
                .combinedClickable(
                    onClick = bubbleClick,
                    onLongClick = { onToggle(message) },
                )
                .semantics { if (imageActions.isNotEmpty()) customActions = imageActions },
            horizontalAlignment = if (incoming) Alignment.Start else Alignment.End,
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (incoming) {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    message.attachments.forEach { attachment ->
                        AsyncImage(
                            model = attachment.partUri,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .padding(bottom = 4.dp)
                                .sizeIn(maxWidth = 240.dp, maxHeight = 240.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .pointerInput(attachment.partUri, selectionActive, message) {
                                    detectTapGestures(
                                        onTap = {
                                            if (selectionActive) currentToggle(message) else currentOpen(attachment.partUri)
                                        },
                                        onLongPress = { currentToggle(message) },
                                    )
                                }
                                .testTag("mms_image"),
                        )
                    }
                    val bodyText = when {
                        message.pendingDownload ->
                            stringResource(R.string.mms_download_failed_retry)
                        else -> message.body.orEmpty()
                    }
                    if (bodyText.isNotEmpty() || message.attachments.isEmpty()) {
                        val linksEnabled = !selectionActive && !message.pendingDownload
                        val links = remember(bodyText, linksEnabled) {
                            if (linksEnabled) MessageLinkifier.detect(bodyText) else emptyList()
                        }
                        val linkColor =
                            if (incoming) MaterialTheme.colorScheme.primary else Color.Unspecified
                        val body = remember(bodyText, links, linkColor) {
                            styledMessageBody(
                                bodyText,
                                links,
                                SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline,
                                ),
                            )
                        }
                        val currentOnLinkTap by rememberUpdatedState(onLinkTap)
                        val currentBubbleClick by rememberUpdatedState(bubbleClick)
                        val currentOnToggle by rememberUpdatedState(onToggle)
                        var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
                        Text(
                            text = body,
                            style = MaterialTheme.typography.bodyLarge,
                            onTextLayout = { layout = it },
                            modifier = if (links.isEmpty()) {
                                Modifier
                            } else {
                                Modifier
                                    .pointerInput(links) {
                                        detectTapGestures(
                                            onTap = { position ->
                                                val link =
                                                    layout?.let { linkAt(it, links, position) }
                                                if (link != null) {
                                                    currentOnLinkTap(link.url)
                                                } else {
                                                    currentBubbleClick()
                                                }
                                            },
                                            onLongPress = { currentOnToggle(message) },
                                        )
                                    }
                                    // The custom tap path carries no semantics of its
                                    // own; expose each link so TalkBack and Switch
                                    // Access can activate it too.
                                    .semantics {
                                        customActions = links.map { link ->
                                            CustomAccessibilityAction(
                                                bodyText.substring(link.start, link.end),
                                            ) {
                                                currentOnLinkTap(link.url)
                                                true
                                            }
                                        }
                                    }
                            },
                        )
                    }
                }
            }
            val statusText = when {
                failed -> stringResource(
                    if (message.isMms) {
                        R.string.message_status_failed
                    } else {
                        R.string.message_status_failed_retry
                    },
                )
                !incoming -> when (message.status) {
                    MessageStatus.SENDING -> stringResource(R.string.message_status_sending)
                    MessageStatus.SENT -> stringResource(R.string.message_status_sent)
                    MessageStatus.DELIVERED -> stringResource(R.string.message_status_delivered)
                    else -> null
                }
                else -> null
            }
            Row(
                modifier = Modifier.padding(top = 2.dp, start = 4.dp, end = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = time,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (statusText != null) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (incoming) Spacer(Modifier.weight(0.2f))
    }
}
