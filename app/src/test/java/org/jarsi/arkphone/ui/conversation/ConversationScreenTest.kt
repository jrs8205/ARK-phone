package org.jarsi.arkphone.ui.conversation

import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.ScheduleState
import android.app.Application
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract.Contacts
import android.text.format.DateFormat
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import kotlinx.coroutines.*
import org.jarsi.arkphone.data.ArkPhoneDatabase
import org.jarsi.arkphone.data.MessageOutbox
import org.jarsi.arkphone.messaging.AndroidScheduleDevice
import org.jarsi.arkphone.messaging.ScheduleEngine
import org.jarsi.arkphone.messaging.SmsSender
import org.jarsi.arkphone.testing.*
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Date
import org.jarsi.arkphone.data.model.Message
import org.jarsi.arkphone.data.model.MessageStatus
import org.jarsi.arkphone.data.model.MmsAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ConversationScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun message(
        id: Long,
        timestamp: Long,
        incoming: Boolean = true,
        body: String = "Moro",
        status: MessageStatus = MessageStatus.NONE,
    ) = Message(
        id = id,
        threadId = 3,
        isMms = false,
        address = "+358441234567",
        body = body,
        timestampMillis = timestamp,
        incoming = incoming,
        status = status,
        subscriptionId = 1,
    )

    private fun setContent(
        messages: List<Message>,
        address: String? = "+358441234567",
        contactId: Long? = null,
        isGroup: Boolean = false,
        onSendText: (String) -> Unit = {},
        onRetryDownload: (Long) -> Unit = {},
        attachedImageUri: String? = null,
        onRemoveAttachment: () -> Unit = {},
        selectedKeys: Set<MessageKey> = emptySet(),
        onToggleMessageSelection: (Message) -> Unit = {},
        onDeleteSelected: () -> Unit = {},
        onShareSelected: () -> Unit = {},
        onRetry: (Message) -> Unit = {},
        onCallNumber: (String) -> Unit = {},
        onOpenLink: (String) -> Unit = {},
        initialComposerText: String = "",
    ) {
        composeRule.setContent {
            ConversationContent(
                uiState = ConversationUiState(
                    loading = false,
                    messages = messages,
                    title = "Matti",
                    address = address,
                    contactId = contactId,
                    isGroup = isGroup,
                    attachedImageUri = attachedImageUri,
                    selectedMessageKeys = selectedKeys,
                ),
                onBack = {},
                onCall = {},
                onOpenContact = {},
                onToggleBlocked = {},
                onDeleteConversation = {},
                onSendText = onSendText,
                onRetry = onRetry,
                onRetryDownload = onRetryDownload,
                onRemoveAttachment = onRemoveAttachment,
                onToggleMessageSelection = onToggleMessageSelection,
                onDeleteSelected = onDeleteSelected,
                onShareSelected = onShareSelected,
                onCallNumber = onCallNumber,
                onOpenLink = onOpenLink,
                initialComposerText = initialComposerText,
            )
        }
    }

    @Test
    fun incomingAndOutgoingBubblesGetTheirOwnTags() {
        setContent(
            listOf(
                message(1, 1_000, incoming = true),
                message(2, 2_000, incoming = false, status = MessageStatus.SENT),
            ),
        )
        composeRule.onNodeWithTag("bubble_in", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("bubble_out", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun failedOutgoingShowsTheRetryHint() {
        setContent(listOf(message(2, 2_000, incoming = false, status = MessageStatus.FAILED)))
        composeRule.onNodeWithText("Failed — tap to retry").assertIsDisplayed()
    }

    @Test
    fun aFailedMmsShowsPlainFailureWithoutARetryPromise() {
        // The retry path only exists for SMS; the label must not promise a
        // tap that does nothing.
        setContent(
            listOf(
                message(2, 2_000, incoming = false, status = MessageStatus.FAILED)
                    .copy(isMms = true),
            ),
        )
        composeRule.onNodeWithText("Failed").assertIsDisplayed()
        composeRule.onNodeWithText("Failed — tap to retry").assertDoesNotExist()
    }

    @Test
    fun anSmsAndAnMmsSharingAnIdRenderTogether() {
        // The sms and mms tables number their rows independently, so one
        // conversation can legally hold an SMS and an MMS with the same id.
        setContent(
            listOf(
                message(1, 1_000, body = "Tekstari"),
                message(1, 2_000, body = "Kuvaviesti").copy(isMms = true),
            ),
        )
        composeRule.onNodeWithText("Tekstari").assertIsDisplayed()
        composeRule.onNodeWithText("Kuvaviesti").assertIsDisplayed()
    }

    @Test
    fun eachDayGetsItsSeparator() {
        val dayOne = 1_000_000_000_000L
        setContent(
            listOf(
                message(1, dayOne),
                message(2, dayOne + 48 * 60 * 60 * 1000L),
            ),
        )
        composeRule.onAllNodesWithTag("day_separator").assertCountEquals(2)
    }

    @Test
    fun typedTextIsSentAndTheFieldCleared() {
        var sent: String? = null
        setContent(listOf(message(1, 1_000)), onSendText = { sent = it })
        composeRule.onNodeWithTag("composer_input").performTextInput("Moro taas")
        composeRule.onNodeWithTag("composer_send").performClick()
        assertEquals("Moro taas", sent)
        composeRule.onNodeWithTag("composer_input").assertTextContains("")
    }

    @Test
    fun sendIsDisabledWhileTheFieldIsBlank() {
        setContent(listOf(message(1, 1_000)))
        composeRule.onNodeWithTag("composer_send").assertIsNotEnabled()
    }

    @Test
    fun longPressOnABubbleTogglesItIntoSelection() {
        var toggled: Message? = null
        setContent(listOf(message(1, 1_000)), onToggleMessageSelection = { toggled = it })
        composeRule.onNodeWithTag("bubble_in", useUnmergedTree = true)
            .performTouchInput { longClick() }
        assertEquals(1L, toggled?.id)
    }

    @Test
    fun selectionModeTapTogglesInsteadOfRetrying() {
        var toggled: Message? = null
        var retried = false
        val failed = message(1, 1_000, incoming = false, status = MessageStatus.FAILED)
        setContent(
            listOf(failed),
            selectedKeys = setOf(MessageKey(9, false)),
            onToggleMessageSelection = { toggled = it },
            onRetry = { retried = true },
        )
        composeRule.onNodeWithTag("bubble_out", useUnmergedTree = true).performClick()
        assertEquals(1L, toggled?.id)
        assertEquals(false, retried)
    }

    @Test
    fun selectionDeleteConfirmsWithTheCountAndDeletes() {
        var deleted = false
        setContent(
            listOf(message(1, 1_000), message(2, 2_000)),
            selectedKeys = setOf(MessageKey(1, false), MessageKey(2, false)),
            onDeleteSelected = { deleted = true },
        )
        composeRule.onNodeWithText("2 selected").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Delete").performClick()
        composeRule.onNodeWithText("Delete 2 messages?").assertIsDisplayed()
        composeRule.onNodeWithText("Delete").performClick()
        assertEquals(true, deleted)
    }

    @Test
    fun sharedTextPrefillsTheComposer() {
        var sent: String? = null
        setContent(
            listOf(message(1, 1_000)),
            onSendText = { sent = it },
            initialComposerText = "Jaettu teksti",
        )
        composeRule.onNodeWithTag("composer_input").assertTextContains("Jaettu teksti")
        composeRule.onNodeWithTag("composer_send").performClick()
        assertEquals("Jaettu teksti", sent)
    }

    @Test
    fun selectionShareForwardsToTheShareAction() {
        var shared = false
        setContent(
            listOf(message(1, 1_000)),
            selectedKeys = setOf(MessageKey(1, false)),
            onShareSelected = { shared = true },
        )
        composeRule.onNodeWithContentDescription("Share").performClick()
        assertEquals(true, shared)
    }

    @Test
    fun menuOffersCopyNumberForSingleConversations() {
        setContent(listOf(message(1, 1_000)))
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Copy number").assertIsDisplayed()
        composeRule.onNodeWithText("Add to contacts").assertIsDisplayed()
    }

    @Test
    fun copyNumberIsAbsentWithoutAnAddress() {
        setContent(listOf(message(1, 1_000)), address = null, isGroup = true)
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Copy number").assertDoesNotExist()
        composeRule.onNodeWithText("Add to contacts").assertDoesNotExist()
    }

    @Test
    fun composerIsDisabledWhenTheOtherPartyIsUnknown() {
        setContent(listOf(message(1, 1_000)), address = null)
        composeRule.onNodeWithTag("composer_input").assertIsNotEnabled()
    }

    @Test
    fun composerIsEnabledForGroupThreads() {
        setContent(listOf(message(1, 1_000)), address = null, isGroup = true)
        composeRule.onNodeWithTag("composer_input").assertIsEnabled()
    }

    @Test
    fun anMmsImageRendersInsideTheBubble() {
        setContent(
            listOf(
                message(1, 1_000).copy(
                    isMms = true,
                    attachments = listOf(MmsAttachment("content://mms/part/901", "image/jpeg")),
                ),
            ),
        )
        composeRule.onNodeWithTag("mms_image", useUnmergedTree = true).assertExists()
    }

    @Test
    fun aPendingDownloadRowFiresTheRetryCallback() {
        var retried: Long? = null
        setContent(
            listOf(message(9, 1_000).copy(isMms = true, pendingDownload = true, body = null)),
            onRetryDownload = { retried = it },
        )
        composeRule.onNodeWithText("Download failed — tap to retry").performClick()
        assertEquals(9L, retried)
    }

    @Test
    fun anAttachmentPreviewShowsAndCanBeRemoved() {
        var removed = false
        setContent(
            listOf(message(1, 1_000)),
            attachedImageUri = "content://media/1",
            onRemoveAttachment = { removed = true },
        )
        composeRule.onNodeWithTag("attachment_preview", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("attachment_remove").performClick()
        assertEquals(true, removed)
    }

    @Test
    fun anAttachmentAloneEnablesSend() {
        setContent(listOf(message(1, 1_000)), attachedImageUri = "content://media/1")
        composeRule.onNodeWithTag("composer_send").assertIsEnabled()
    }

    // Robolectric's glyph boxes are reliable only for the first character of a style
    // run, so always target a run-initial index: a link's start, or 0 for plain text.
    private fun SemanticsNodeInteraction.tapAtChar(index: Int) {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val center = layouts.first().getBoundingBox(index).center
        performTouchInput { click(center) }
    }

    private fun SemanticsNodeInteraction.longPressAtChar(index: Int) {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val center = layouts.first().getBoundingBox(index).center
        performTouchInput { longClick(center) }
    }

    @Test
    fun tappingALinkOpensIt() {
        var opened: String? = null
        setContent(
            listOf(message(1, 1_000, body = "Katso https://yle.fi nyt")),
            onOpenLink = { opened = it },
        )
        composeRule.onNodeWithText("Katso https://yle.fi nyt", useUnmergedTree = true)
            .tapAtChar(6)
        assertEquals("https://yle.fi", opened)
    }

    @Test
    fun aLinkTapLosesToActiveSelectionMode() {
        var opened: String? = null
        var toggled: Message? = null
        setContent(
            listOf(message(1, 1_000, body = "Katso https://yle.fi nyt")),
            selectedKeys = setOf(MessageKey(99, false)),
            onToggleMessageSelection = { toggled = it },
            onOpenLink = { opened = it },
        )
        composeRule.onNodeWithText("Katso https://yle.fi nyt", useUnmergedTree = true)
            .tapAtChar(6)
        assertNull(opened)
        assertEquals(1L, toggled?.id)
    }

    @Test
    fun longPressOnALinkStartsSelection() {
        var opened: String? = null
        var toggled: Message? = null
        setContent(
            listOf(message(1, 1_000, body = "Katso https://yle.fi nyt")),
            onToggleMessageSelection = { toggled = it },
            onOpenLink = { opened = it },
        )
        composeRule.onNodeWithText("Katso https://yle.fi nyt", useUnmergedTree = true)
            .longPressAtChar(6)
        assertNull(opened)
        assertEquals(1L, toggled?.id)
    }

    @Test
    fun aFailedSmsRetriesFromPlainTextButOpensItsLink() {
        var retried = false
        var opened: String? = null
        setContent(
            listOf(
                message(
                    2,
                    2_000,
                    incoming = false,
                    body = "uusi yritys https://yle.fi",
                    status = MessageStatus.FAILED,
                ),
            ),
            onRetry = { retried = true },
            onOpenLink = { opened = it },
        )
        val bubbleText =
            composeRule.onNodeWithText("uusi yritys https://yle.fi", useUnmergedTree = true)
        bubbleText.tapAtChar(0)
        assertTrue(retried)
        assertNull(opened)
        bubbleText.tapAtChar(12)
        assertEquals("https://yle.fi", opened)
    }

    @Test
    fun tappingAPhoneNumberOffersCallCopyCancel() {
        var called: String? = null
        setContent(
            listOf(message(1, 1_000, body = "soita 040 1234567")),
            onCallNumber = { called = it },
        )
        composeRule.onNodeWithText("soita 040 1234567", useUnmergedTree = true).tapAtChar(6)
        composeRule.onNodeWithText("0401234567").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
        composeRule.onNodeWithText("Call").performClick()
        assertEquals("0401234567", called)
        composeRule.onNodeWithText("0401234567").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun linksAreExposedAsAccessibilityActions() {
        var opened: String? = null
        setContent(
            listOf(message(1, 1_000, body = "Katso https://yle.fi nyt")),
            onOpenLink = { opened = it },
        )
        composeRule.onNodeWithText("Katso https://yle.fi nyt", useUnmergedTree = true)
            .performCustomAccessibilityActionWithLabel("https://yle.fi")
        assertEquals("https://yle.fi", opened)
    }

    @Test
    fun tappingTheCheckboxTogglesTheMessage() {
        var toggled: Message? = null
        setContent(
            listOf(message(1, 1_000), message(2, 2_000)),
            selectedKeys = setOf(MessageKey(1, false)),
            onToggleMessageSelection = { toggled = it },
        )
        composeRule.onAllNodesWithTag("select_message")[1].performClick()
        assertEquals(2L, toggled?.id)
        composeRule.onAllNodesWithTag("select_message")[0].performClick()
        assertEquals(1L, toggled?.id)
    }

    @Test
    fun selectionSurvivesTheFullLongPressFlow() {
        val selected = mutableStateOf(setOf<MessageKey>())
        composeRule.setContent {
            ConversationContent(
                uiState = ConversationUiState(
                    loading = false,
                    messages = listOf(
                        message(1, 1_000, body = "Katso https://yle.fi nyt"),
                        message(2, 2_000, body = "Moro vaan"),
                    ),
                    title = "Matti",
                    address = "+358441234567",
                    selectedMessageKeys = selected.value,
                ),
                onBack = {},
                onCall = {},
                onOpenContact = {},
                onToggleBlocked = {},
                onDeleteConversation = {},
                onToggleMessageSelection = { m ->
                    val k = m.selectionKey
                    selected.value =
                        if (k in selected.value) selected.value - k else selected.value + k
                },
            )
        }
        composeRule.onNodeWithText("Katso https://yle.fi nyt", useUnmergedTree = true)
            .longPressAtChar(6)
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
        composeRule.onNodeWithText("Moro vaan", useUnmergedTree = true)
            .performTouchInput { longClick() }
        composeRule.onNodeWithText("2 selected").assertIsDisplayed()
        composeRule.onNodeWithText("Moro vaan", useUnmergedTree = true).performClick()
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
        composeRule.onNodeWithText("Katso https://yle.fi nyt", useUnmergedTree = true)
            .tapAtChar(6)
        composeRule.onNodeWithText("1 selected").assertDoesNotExist()
    }

    @Test
    fun copyingFromTheNumberDialogFillsTheClipboard() {
        setContent(listOf(message(1, 1_000, body = "soita 040 1234567")))
        composeRule.onNodeWithText("soita 040 1234567", useUnmergedTree = true).tapAtChar(6)
        composeRule.onNodeWithText("Copy").performClick()
        val clipboard = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(ClipboardManager::class.java)
        assertEquals("0401234567", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        composeRule.onNodeWithText("Copy").assertDoesNotExist()
    }

    @Test
    fun everyOutgoingMessageKeepsItsStatusVisible() {
        // The provider keeps TYPE/STATUS per row, so the label must not be
        // limited to the newest message: delivery evidence stays readable
        // for old messages too.
        setContent(
            listOf(
                message(1, 1_000, incoming = false, status = MessageStatus.SENT),
                message(2, 2_000, incoming = false, status = MessageStatus.DELIVERED),
            ),
        )
        composeRule.onNodeWithText("Sent").assertIsDisplayed()
        composeRule.onNodeWithText("Delivered").assertIsDisplayed()
    }

    @Test
    fun senderIdsWithDigitsAreNotContacts() {
        setContent(listOf(message(1, 1000)), address = "Bank123")
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Add to contacts").assertDoesNotExist()
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
    }

    @Test
    fun mergedMessagesIncludeTheirOwnTimeAndStatus() {
        val format = DateFormat.getTimeFormat(ApplicationProvider.getApplicationContext())
        setContent(
            listOf(
                message(1, 1000, body = "First"),
                message(2, 61000, incoming = false, body = "Second", status = MessageStatus.SENT),
            ),
        )
        composeRule.onNodeWithText("First").assertTextContains(format.format(Date(1000)))
        composeRule.onNodeWithText("Second").assertTextContains(format.format(Date(61000)))
            .assertTextContains("Sent")
    }

    @Test
    fun attachUsesAddPhotoAndKeepsItsAccessibleLabel() {
        setContent(listOf(message(1, 1000)))
        assertEquals(Icons.Filled.AddPhotoAlternate, ComposerAttachIcon)
        composeRule.onNodeWithTag("composer_attach").assertContentDescriptionEquals("Attach picture")
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun imageOnlyMmsKeepsTimeAndAnAccessibleOpenActionOnTheBubble() {
        setContent(
            listOf(message(1, 1000, body = "").copy(
                isMms = true,
                attachments = listOf(MmsAttachment("content://mms/part/901", "image/jpeg")),
            )),
        )
        val time = DateFormat.getTimeFormat(ApplicationProvider.getApplicationContext()).format(Date(1000))
        composeRule.onNodeWithTag("bubble_in").assertTextContains(time)
            .performCustomAccessibilityActionWithLabel("Open picture 1")
        composeRule.onNodeWithTag("mms_image_viewer").assertExists()
    }

    @Test
    fun savedRecipientOffersEditInsteadOfAdd() {
        setContent(listOf(message(1, 1000)), contactId = 9)
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Edit contact").assertIsDisplayed()
        composeRule.onNodeWithText("Add to contacts").assertDoesNotExist()
        composeRule.onNodeWithText("Edit contact").performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_EDIT, intent.action)
        assertEquals(ContentUris.withAppendedId(Contacts.CONTENT_URI, 9), intent.data)
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun mergedMmsKeepsBothLinkAndImageActions() {
        var opened = ""
        setContent(
            listOf(message(1, 1000, body = "See https://yle.fi").copy(
                isMms = true,
                attachments = listOf(MmsAttachment("content://mms/part/901", "image/jpeg")),
            )),
            onOpenLink = { opened = it },
        )
        val bubble = composeRule.onNodeWithTag("bubble_in")
        bubble.performCustomAccessibilityActionWithLabel("https://yle.fi")
        assertEquals("https://yle.fi", opened)
        bubble.performCustomAccessibilityActionWithLabel("Open picture 1")
        composeRule.onNodeWithTag("mms_image_viewer").assertExists()
    }

    @Test
    fun shortIncomingAndOutgoingTimestampsFollowTheirBubbleEdges() {
        val format = DateFormat.getTimeFormat(ApplicationProvider.getApplicationContext())
        setContent(listOf(message(1, 1000, body = "A"), message(2, 61000, incoming = false, body = "B")))
        val middle = composeRule.onRoot().fetchSemanticsNode().boundsInRoot.center.x
        fun timeBounds(millis: Long) = composeRule.onNodeWithText(format.format(Date(millis)), useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertTrue(timeBounds(1000).right < middle)
        assertTrue(timeBounds(61000).left > middle)
    }

    @Test
    fun longPressRequestsSchedulingAndNeverAlsoSends() {
        var scheduled = false
        composeRule.setContent {
            ConversationContent(ConversationUiState(loading = false, address = "12345"), {}, {}, {}, {}, {},
                onSendText = { error("long press also sent") },
                onSchedule = { scheduled = true }, initialComposerText = ".")
        }
        composeRule.onNodeWithTag("composer_send").performTouchInput { longClick() }
        composeRule.runOnIdle { org.junit.Assert.assertTrue(scheduled) }
    }

    @Test
    fun unknownIsActionableAndDeletionWarnsAboutScheduledMessages() {
        val row = ScheduledSms(
            "key", "12345", "uncertain", 2_000, 7, "here", 1,
            state = ScheduleState.UNKNOWN,
        )
        var opened = false
        composeRule.setContent {
            ConversationContent(ConversationUiState(loading = false, address = "12345"), {}, {}, {}, {}, {},
                scheduled = listOf(row), onScheduledClick = { opened = it == row })
        }
        composeRule.onNodeWithText("This message may not have been sent").performClick()
        composeRule.runOnIdle { org.junit.Assert.assertTrue(opened) }
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Delete conversation").performClick()
        composeRule.onNodeWithText("Scheduled messages will also be canceled.", substring = true).assertExists()
    }

    @Test
    fun focusedComposerAcceptsTheNextMessageThroughoutASuspendedSend() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, ArkPhoneDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store = MessageOutbox(db, { "FI" }, { 42L }, scope, Dispatchers.IO)
        val role = FakeSmsRole(true)
        val sims = FakeSimRepository()
        val device = AndroidScheduleDevice(app, FakePermissionChecker(), role, sims)
        val entered = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        val sender = object : SmsSender by FakeSmsSender() {
            override suspend fun send(address: String, body: String): android.net.Uri {
                entered.complete(body)
                release.await()
                return android.content.ContentUris.withAppendedId(android.provider.Telephony.Sms.CONTENT_URI, 42)
            }
        }
        val composer = MessageComposer(store, ScheduleEngine(store, sender, device), device, sims)
        val repo = FakeMessagesRepository()
        repo.recipientsByThread[3L] = listOf("0401234567")
        val model = ConversationViewModel(repo, FakeContactsRepository(), FakeBlockedNumbersRepository(),
            sender, FakeMmsSender(), role, FakeMessageSharer(), FakeMessageNotifier(), composer)
        try {
            composeRule.runOnUiThread { model.open(3L) }
            composeRule.setContent { ConversationScreen(model, {}, {}, {}) }
            composeRule.waitUntil(5_000) { composer.draft.ready && !model.uiState.value.loading }
            val field = composeRule.onNodeWithTag("composer_input")
            val send = composeRule.onNodeWithTag("composer_send")
            field.performClick().performTextInput("first")
            field.assertIsFocused()
            send.performClick()
            composeRule.waitUntil(5_000) { entered.isCompleted }
            assertEquals("first", runBlocking { entered.await() })
            field.assertIsEnabled().assertIsFocused().performTextInput("next")
            field.assertTextContains("next")
            send.assertIsNotEnabled()
            release.complete(Unit)
            composeRule.waitUntil(5_000) { !composer.draft.busy }
            field.assertIsEnabled().assertIsFocused().assertTextContains("next")
            send.assertIsEnabled()
            composeRule.runOnIdle { composer.draft.flush() }
            val stored = scope.async(Dispatchers.IO) {
                store.locked { store.dao.draft(composer.draft.key)?.body }
            }
            composeRule.waitUntil(5_000) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                stored.isCompleted
            }
            assertEquals("next", runBlocking { stored.await() })
        } finally {
            release.complete(Unit)
            model.viewModelScope.cancel()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun aFutureMessageShowsTheAccessRequirementWhenAlarmsAreUnavailable() {
        val row = ScheduledSms("key", "12345", "later", 20_000, 7, "here", 1)
        composeRule.setContent {
            ConversationContent(ConversationUiState(loading = false, address = "12345"), {}, {}, {}, {}, {},
                scheduled = listOf(row), exact = false)
        }
        val context = ApplicationProvider.getApplicationContext<Application>()
        composeRule.onNodeWithText(context.getString(org.jarsi.arkphone.R.string.schedule_access)).assertExists()
    }

    @Test
    fun deletionWarningWaitsForLocalSchedulesEvenBeforeBubblesLoad() {
        composeRule.setContent {
            ConversationContent(ConversationUiState(loading = false), {}, {}, {}, {}, {},
                checkSchedulesOnDelete = { true })
        }
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Delete conversation").performClick()
        composeRule.onNodeWithText("Scheduled messages will also be canceled.", substring = true).assertExists()
    }
}
