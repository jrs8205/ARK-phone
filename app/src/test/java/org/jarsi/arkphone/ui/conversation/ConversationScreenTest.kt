package org.jarsi.arkphone.ui.conversation

import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.MessageTemplate
import org.jarsi.arkphone.data.ScheduleState
import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import java.io.File
import org.jarsi.arkphone.data.model.SimCard
import org.robolectric.shadows.ShadowSubscriptionManager
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.ContactsContract.Contacts
import android.text.format.DateFormat
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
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
import kotlinx.coroutines.test.StandardTestDispatcher
import org.jarsi.arkphone.data.ArkPhoneDatabase
import org.jarsi.arkphone.data.MessageOutbox
import org.jarsi.arkphone.messaging.AndroidMessageSharer
import org.jarsi.arkphone.messaging.AndroidScheduleDevice
import org.jarsi.arkphone.messaging.MessageSharer
import org.jarsi.arkphone.messaging.ScheduleDevice
import org.jarsi.arkphone.messaging.ScheduleEngine
import org.jarsi.arkphone.messaging.SmsSender
import org.jarsi.arkphone.testing.*
import org.jarsi.arkphone.ui.contactcard.ContactCardActivity
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.assertIsSelected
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
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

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
        onClearSelection: () -> Unit = {},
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
                onClearSelection = onClearSelection,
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

    private fun pictureOnly() = message(2, 2_000).copy(
        isMms = true,
        body = null,
        attachments = listOf(MmsAttachment("content://mms/part/901", "image/jpeg")),
    )

    // Keep application startup jobs out of the selection tests. The screen fixture
    // owns its in-memory database and drains it on the test dispatcher.
    @Test
    @Config(application = Application::class)
    fun copyMatchesShareInConversationOrderAndEndsSelection() {
        val selected = listOf(
            message(4, 1_000, body = " First\nline "),
            pictureOnly(),
            message(3, 3_000, body = " \t\n"),
            message(1, 4_000, body = "Last").copy(isMms = true),
        )
        // The unselected SMS has the same provider id as the selected picture.
        val history = selected + message(2, 5_000, body = "Unselected")
        val app = ApplicationProvider.getApplicationContext<Application>()
        val sharer = AndroidMessageSharer(app, Dispatchers.Unconfined).apply { shareUriFor = Uri::fromFile }
        withScheduleScreen(history = history, sharer = sharer) { model ->
            fun selectInReverse() = composeRule.runOnIdle {
                selected.asReversed().forEach(model::onToggleMessageSelection)
            }
            selectInReverse()
            composeRule.onNodeWithContentDescription("Copy").performClick()
            composeRule.onNodeWithContentDescription("Exit selection").assertDoesNotExist()
            assertTrue(model.uiState.value.selectedMessageKeys.isEmpty())

            val clip = requireNotNull(app.getSystemService(ClipboardManager::class.java).primaryClip)
            assertEquals(1, clip.itemCount)
            assertEquals("text/plain", clip.description.getMimeType(0))
            val copied = clip.getItemAt(0).text.toString()
            assertEquals(" First\nline \nLast", copied)

            // Repeat the same selection and compare with the intent inside the system chooser.
            shadowOf(app.contentResolver).registerInputStream(
                Uri.parse(selected[1].attachments.single().partUri), ByteArrayInputStream(byteArrayOf(1)),
            )
            selectInReverse()
            composeRule.onNodeWithContentDescription("Share").performClick()
            composeRule.onNodeWithContentDescription("Exit selection").assertDoesNotExist()
            val chooser = shadowOf(app).nextStartedActivity
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val share = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals("image/jpeg", share.type)
            assertEquals(copied, share.getStringExtra(Intent.EXTRA_TEXT))
        }
    }

    @Test
    @Config(application = Application::class)
    fun copyExcludesAnOutgoingRowOnceItsScheduleIsLoaded() {
        val sms = message(1, 1_000, incoming = false, body = "Later")
        val picture = pictureOnly()
        withScheduleScreen(history = listOf(sms, picture)) { model ->
            composeRule.runOnIdle {
                model.onToggleMessageSelection(sms)
                model.onToggleMessageSelection(picture)
            }
            composeRule.onNodeWithContentDescription("Copy").assertIsDisplayed()
            val schedule = ScheduledSms(
                requireNotNull(model.composer).draft.key, "0401234567", "Later", 20_000, 1,
                "test-installation", 42, state = ScheduleState.UNKNOWN, providerId = sms.id,
            )
            scope.launch { dao.insert(schedule) }
            drainOutbox()
            composeRule.onNodeWithText("This message may not have been sent").assertIsNotEnabled()
            composeRule.onNodeWithContentDescription("Copy").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Share").assertIsDisplayed()
        }
    }

    @Test
    @Config(application = Application::class)
    fun pictureOnlySelectionKeepsShareAndDeleteWithoutCopy() {
        val picture = pictureOnly()
        setContent(listOf(picture), selectedKeys = setOf(picture.selectionKey))
        composeRule.onNodeWithContentDescription("Copy").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Share").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithContentDescription("Delete").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    @Config(application = Application::class)
    fun removingTheLastTextHidesCopyEvenWithWhitespaceSelected() {
        val blank = message(1, 1_000, body = " \n\t")
        val text = message(2, 2_000, body = "Hello")
        withScheduleScreen(history = listOf(blank, text)) { model ->
            composeRule.runOnIdle { model.onToggleMessageSelection(blank) }
            composeRule.onNodeWithContentDescription("Share").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("Copy").assertDoesNotExist()
            composeRule.runOnIdle { model.onToggleMessageSelection(text) }
            composeRule.onNodeWithContentDescription("Copy").assertIsDisplayed()
            composeRule.runOnIdle { model.onToggleMessageSelection(text) }
            composeRule.onNodeWithContentDescription("Copy").assertDoesNotExist()
        }
    }

    @Test
    @Config(sdk = [32, 33], application = Application::class)
    fun copyPreservesTheBodyBeforeClearingAndOnlyConfirmsBelowAndroid13() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        // MessageTimes registers a non-exported receiver. Robolectric on API 32
        // does not grant the signature permission from the merged manifest.
        if (Build.VERSION.SDK_INT < 33) {
            shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val body = "  First line\nSecond line  "
        val item = message(1, 1_000, body = body)
        var textAtClear: String? = null
        setContent(
            listOf(item),
            selectedKeys = setOf(item.selectionKey),
            onClearSelection = { textAtClear = clipboard.primaryClip?.getItemAt(0)?.text?.toString() },
        )
        composeRule.onNodeWithContentDescription("Copy").performClick()
        assertEquals(body, textAtClear)
        val extras = clipboard.primaryClipDescription!!.extras
        assertTrue(extras?.getBoolean("android.content.extra.IS_SENSITIVE") != true)
        if (Build.VERSION.SDK_INT < 33) {
            assertEquals("Text copied", ShadowToast.getTextOfLatestToast())
            assertEquals(Toast.LENGTH_SHORT, ShadowToast.getLatestToast().duration)
        } else {
            assertNull(ShadowToast.getLatestToast())
        }
    }

    @Test
    @Config(qualifiers = "w480dp-h800dp", application = Application::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun selectionShowsTheFullCountWhenItFits() {
        val item = message(1, 1_000)
        setContent(listOf(item), selectedKeys = setOf(item.selectionKey))
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp", application = Application::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowSelectionKeepsTheCountAndFourSeparateTargetsAtDoubleFontSize() {
        val history = (1L..12L).map { message(it, it * 1_000) }
        withScheduleScreen(fontScale = 2f, history = history) { model ->
            composeRule.runOnIdle { history.forEach(model::onToggleMessageSelection) }
            val screen = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
            val buttons = listOf("Exit selection", "Copy", "Share", "Delete").map {
                composeRule.onNodeWithContentDescription(it).assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot
            }
            val number = composeRule.onNodeWithText("12", useUnmergedTree = true).assertIsDisplayed()
            val count = number.fetchSemanticsNode().boundsInRoot
            val layouts = mutableListOf<TextLayoutResult>()
            number.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertEquals(2, layout.getLineEnd(0, visibleEnd = true))
            assertTrue(layout.multiParagraph.maxIntrinsicWidth <= count.width)
            assertTrue(layout.multiParagraph.height <= count.height)
            composeRule.onNodeWithContentDescription("12 selected").assertIsDisplayed()
            with(composeRule.density) {
                assertEquals(320.dp.toPx(), screen.width, 1f)
                buttons.forEach {
                    assertTrue("Touch bounds $it", it.width >= 48.dp.toPx() - 1 && it.height >= 48.dp.toPx() - 1)
                    assertTrue(it.left >= screen.left && it.right <= screen.right)
                }
            }
            assertTrue(buttons[0].right <= count.left && count.right <= buttons[1].left)
            assertTrue(buttons.zipWithNext().all { (left, right) -> left.right <= right.left })
        }
    }

    @Test
    fun menuOffersCopyNumberForSingleConversations() {
        setContent(listOf(message(1, 1_000)))
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Copy number").assertIsDisplayed()
        composeRule.onNodeWithText("Add to contacts").assertIsDisplayed()
        composeRule.onNodeWithText("Show contact").assertDoesNotExist()
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
    }

    @Test
    fun copyNumberIsAbsentWithoutAnAddress() {
        setContent(listOf(message(1, 1_000)), address = null, isGroup = true)
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Copy number").assertDoesNotExist()
        composeRule.onNodeWithText("Add to contacts").assertDoesNotExist()
        composeRule.onNodeWithText("Show contact").assertDoesNotExist()
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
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
        composeRule.onNodeWithText("Show contact").assertDoesNotExist()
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
    fun savedRecipientOpensTheLocalCardFromAboveEdit() {
        setContent(listOf(message(1, 1000)), contactId = 51)
        composeRule.onNodeWithContentDescription("More options").performClick()
        val show = composeRule.onNodeWithText("Show contact").assertIsDisplayed()
        val edit = composeRule.onNodeWithText("Edit contact").assertIsDisplayed()
        assertTrue(show.fetchSemanticsNode().boundsInRoot.bottom <= edit.fetchSemanticsNode().boundsInRoot.top)
        show.performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(ContactCardActivity::class.java.name, intent.component?.className)
        assertEquals(51L, intent.getLongExtra("org.jarsi.arkphone.extra.CONTACT_ID", -1))
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
    }

    @Test
    fun pendingRecipientLookupDoesNotExposeAStaleCard() {
        composeRule.setContent {
            ConversationContent(
                ConversationUiState(loading = false, address = "0401234567", contactId = 9, contactPending = true),
                {}, {}, {}, {}, {},
            )
        }
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Show contact").assertDoesNotExist()
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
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
    fun scheduleClockRequiresTextAndDisappearsWithAnImage() = withScheduleScreen { model ->
        val clock = composeRule.onNodeWithContentDescription("Schedule message")
        val field = composeRule.onNodeWithTag("composer_input")
        clock.assertDoesNotExist()
        field.performTextInput("   ")
        clock.assertDoesNotExist()
        field.performTextInput("later")
        clock.assertIsDisplayed().assertIsEnabled()
        composeRule.runOnUiThread { model.onAttachImage(android.net.Uri.parse("content://test/image")) }
        composeRule.onNodeWithTag("attachment_remove").assertIsDisplayed()
        clock.assertDoesNotExist()
        composeRule.onNodeWithTag("attachment_remove").performClick()
        clock.assertIsDisplayed().performClick()
        val app = ApplicationProvider.getApplicationContext<Application>()
        composeRule.onNodeWithText(app.getString(org.jarsi.arkphone.R.string.schedule_access)).assertExists()
        field.assertTextContains("   later")
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp")
    fun clockSitsBetweenInputAndSendAndExplainsItselfOnLongPress() = withScheduleScreen {
        val field = composeRule.onNodeWithTag("composer_input")
        field.performTextInput("later")
        val clock = composeRule.onNodeWithContentDescription("Schedule message")
        val input = field.fetchSemanticsNode().boundsInRoot
        val schedule = clock.fetchSemanticsNode().boundsInRoot
        val send = composeRule.onNodeWithTag("composer_send").fetchSemanticsNode().boundsInRoot
        assertTrue(input.right <= schedule.left && schedule.right <= send.left)
        assertEquals(input.bottom, schedule.bottom, 1f)
        assertEquals(schedule.bottom, send.bottom, 1f)
        clock.performTouchInput { longClick() }
        composeRule.onNodeWithText("Schedule message").assertIsDisplayed()
        val app = ApplicationProvider.getApplicationContext<Application>()
        composeRule.onNodeWithText(app.getString(org.jarsi.arkphone.R.string.schedule_access)).assertDoesNotExist()
    }

    @Test
    fun aGroupWithTextStillOnlyOffersImmediateSend() =
        withScheduleScreen(listOf("0401234567", "0501112223")) {
            composeRule.onNodeWithTag("composer_input").performTextInput("group")
            composeRule.onNodeWithTag("composer_send").assertIsEnabled()
            composeRule.onNodeWithContentDescription("Schedule message").assertDoesNotExist()
        }

    @Test
    fun aSenderIdIsNotASchedulingTarget() = withScheduleScreen(listOf("INFO123")) {
        composeRule.onNodeWithTag("composer_input").performTextInput("hello")
        composeRule.onNodeWithContentDescription("Schedule message").assertDoesNotExist()
    }

    @Test
    fun aFallbackMessageAddressDoesNotConfirmTheThreadRecipient() = withScheduleScreen(emptyList(), rows = templates) { model ->
        assertEquals("+358441234567", model.uiState.value.address)
        composeRule.onNodeWithTag("composer_input").assertIsNotEnabled()
        composeRule.onNodeWithTag("composer_templates").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Schedule message").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w200dp-h800dp")
    fun veryNarrowWindowsCanGiveTheEditorAWholeLine() = withScheduleScreen(fontScale = 2f) {
        val field = composeRule.onNodeWithTag("composer_input")
        field.performTextInput("hello")
        val input = field.fetchSemanticsNode().boundsInRoot
        assertTrue(input.width >= with(composeRule.density) { 144.dp.toPx() } - 1)
        val attach = composeRule.onNodeWithTag("composer_attach").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val clock = composeRule.onNodeWithContentDescription("Schedule message").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val send = composeRule.onNodeWithTag("composer_send").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(input.bottom <= attach.top && attach.right <= clock.left && clock.right <= send.left)
    }

    @Test
    @Config(qualifiers = "w280dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowComposerKeepsReadableInputAndBothActionsAtDoubleFontSize() =
        withScheduleScreen(fontScale = 2f, exact = true) {
            val field = composeRule.onNodeWithTag("composer_input")
            field.performClick().performTextInput("message")
            field.assertIsFocused()
            val clock = composeRule.onNodeWithContentDescription("Schedule message").assertIsDisplayed()
            val send = composeRule.onNodeWithTag("composer_send").assertIsDisplayed()
            val screen = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
            val input = field.fetchSemanticsNode().boundsInRoot
            val schedule = clock.fetchSemanticsNode().boundsInRoot
            val submit = send.fetchSemanticsNode().boundsInRoot
            with(composeRule.density) {
                assertEquals(280.dp.toPx(), screen.width, 1f)
                assertTrue(input.width >= 144.dp.toPx() - 1)
                assertEquals(48.dp.toPx(), schedule.width, 1f)
                assertEquals(48.dp.toPx(), schedule.height, 1f)
                assertEquals(48.dp.toPx(), submit.width, 1f)
                assertTrue(submit.right <= screen.right && schedule.right <= submit.left)
                assertTrue(input.bottom <= schedule.top)
            }
            clock.performClick()
            val app = ApplicationProvider.getApplicationContext<Application>()
            composeRule.onNodeWithText(app.getString(org.jarsi.arkphone.R.string.schedule_time)).assertExists()
        }

    private val outboxDispatcher by lazy { StandardTestDispatcher() }

    // Drain queued work at the current virtual time without firing the draft debounce.
    // Main.immediate continuations can resume on the same thread as the Compose rule.
    private fun drainOutbox() {
        composeRule.runOnIdle { outboxDispatcher.scheduler.runCurrent() }
        composeRule.waitForIdle()
    }

    private val templates = listOf(MessageTemplate("trip", "Trip", "On my way\n🙂"))

    private fun withScheduleScreen(
        recipients: List<String> = listOf("0401234567"),
        fontScale: Float = 1f,
        exact: Boolean = false,
        sender: SmsSender = FakeSmsSender(),
        sims: FakeSimRepository = FakeSimRepository(),
        mms: FakeMmsSender = FakeMmsSender(),
        history: List<Message> = emptyList(),
        camera: CameraPhotos? = null,
        sharer: MessageSharer = FakeMessageSharer(),
        prefill: String? = null,
        existing: String? = null,
        keypad: Boolean = false,
        rows: List<MessageTemplate> = emptyList(),
        check: MessageOutbox.(ConversationViewModel) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, ArkPhoneDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(outboxDispatcher.asExecutor())
            .setTransactionExecutor(outboxDispatcher.asExecutor())
            .build()
        val scope = CoroutineScope(SupervisorJob() + outboxDispatcher)
        val store = MessageOutbox(db, { "FI" }, { 42L }, scope, outboxDispatcher)
        val role = FakeSmsRole(true)
        val device = object : ScheduleDevice by AndroidScheduleDevice(app, FakePermissionChecker(), role, sims) {
            override fun exactAllowed() = exact
            override fun installation() = "test-installation"
        }
        val composer = MessageComposer(store, ScheduleEngine(store, sender, device), device, sims)
        val repo = FakeMessagesRepository().apply {
            recipientsByThread[3L] = recipients
            messagesByThread[3L] = kotlinx.coroutines.flow.MutableStateFlow(history)
            if (recipients.isEmpty()) messagesByThread[3L] = kotlinx.coroutines.flow.MutableStateFlow(listOf(message(1, 0)))
        }
        val model = ConversationViewModel(repo, FakeContactsRepository(), FakeBlockedNumbersRepository(),
            sender, mms, role, sharer, FakeMessageNotifier(), composer, camera)
        try {
            if (existing != null) {
                scope.launch {
                    store.dao.save(org.jarsi.arkphone.data.MessageDraft(
                        store.resolveKey(recipients), recipients, existing, 42L))
                }
                composeRule.runOnUiThread { outboxDispatcher.scheduler.runCurrent() }
            }
            composeRule.runOnUiThread { model.open(3L, prefill, fromKeypad = keypad) }
            composeRule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    ConversationScreen(model, {}, {}, {}, templates = rows, fromTemplate = keypad && prefill != null)
                }
            }
            drainOutbox()
            if (!model.keypadUnavailable.value) assertEquals(false, model.uiState.value.loading)
            assertEquals(recipients.isNotEmpty() && !model.keypadUnavailable.value, composer.draft.ready)
            store.check(model)
        } finally {
            model.viewModelScope.cancel()
            scope.cancel()
            outboxDispatcher.scheduler.runCurrent()
            db.close()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun templateChipUpdatesTheRealDraftWithoutSending() {
        val sender = FakeSmsSender()
        withScheduleScreen(existing = "Before", sender = sender, rows = templates) { model ->
            val draft = requireNotNull(model.composer).draft
            val field = composeRule.onNodeWithTag("composer_input")
            field.performTextInput("!")
            composeRule.onNodeWithTag("composer_templates").performScrollToIndex(1)
            composeRule.onNodeWithText("Trip").performClick()
            val expected = "Before! On my way\n🙂"
            field.assertIsFocused().assertTextContains(expected)
            composeRule.runOnIdle {
                assertEquals(expected.length, draft.value.selection.start)
                draft.flush()
            }
            val stored = scope.async { locked { dao.draft(draft.key)?.body } }
            drainOutbox()
            assertEquals(expected, stored.getCompleted())
            assertTrue(sender.sent.isEmpty())
        }
    }

    @Test
    fun keypadTemplateShowsKeepAndReplaceWithoutSending() {
        val sender = FakeSmsSender()
        withScheduleScreen(sender = sender, prefill = "Template", existing = "Draft text", keypad = true, rows = templates) {
            composeRule.onNodeWithTag("composer_input").assertIsNotEnabled()
            composeRule.onNodeWithTag("composer_templates").assertDoesNotExist()
            composeRule.onNodeWithText("Keep draft").assertExists()
            composeRule.onNodeWithText("Use shared text").assertDoesNotExist()
            composeRule.onNodeWithText("Replace draft").performClick()
            drainOutbox()
            composeRule.onNodeWithTag("composer_input").assertTextContains("Template")
            assertTrue(sender.sent.isEmpty())
        }
    }

    @Test
    fun keypadKeepLeavesTheOriginalVisible() =
        withScheduleScreen(prefill = "Template", existing = "Original", keypad = true) {
            composeRule.onNodeWithText("Keep draft").performClick()
            composeRule.onNodeWithTag("composer_input").assertTextContains("Original")
        }

    @Test
    fun sharingKeepsItsOwnQuestion() =
        withScheduleScreen(prefill = "Shared", existing = "Original") {
            composeRule.onNodeWithText("Use shared text").performClick()
            composeRule.onNodeWithTag("composer_input").assertTextContains("Shared")
        }

    @Test
    fun keypadFreshPrefillDoesNotSendOrLoseSimChoice() {
        val sender = FakeSmsSender()
        withScheduleScreen(sender = sender, sims = FakeSimRepository(cards(3, 5)),
            prefill = "Trip\n🙂", keypad = true) {
            composeRule.onNodeWithTag("composer_input").assertTextContains("Trip\n🙂")
            composeRule.onNodeWithTag("composer_sim").assertIsEnabled()
            assertTrue(sender.sent.isEmpty())
        }
    }

    @Test
    fun unexpectedGroupCannotReceiveKeypadText() =
        withScheduleScreen(recipients = listOf("0401234567", "0411234567"), prefill = "Template", keypad = true) { model ->
            assertTrue(model.keypadUnavailable.value)
            assertEquals("", requireNotNull(model.composer).draft.value.text)
        }

    @Test
    fun missingKeypadRecipientReportsFailureEvenWithAnOldMessage() =
        withScheduleScreen(recipients = emptyList(), prefill = "Template", keypad = true) { model ->
            assertTrue(model.keypadUnavailable.value)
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
    @OptIn(ExperimentalCoroutinesApi::class)
    fun focusedComposerAcceptsTheNextMessageThroughoutASuspendedSend() {
        var submitted: String? = null
        val release = CompletableDeferred<Unit>()
        val sender = object : SmsSender by FakeSmsSender() {
            override suspend fun send(address: String, body: String): android.net.Uri {
                submitted = body
                release.await()
                return android.content.ContentUris.withAppendedId(android.provider.Telephony.Sms.CONTENT_URI, 42)
            }
        }
        withScheduleScreen(sender = sender, rows = templates) { model ->
            val draft = requireNotNull(model.composer).draft
            val field = composeRule.onNodeWithTag("composer_input")
            val send = composeRule.onNodeWithTag("composer_send")
            field.performClick().performTextInput("first")
            field.assertIsFocused()
            val strip = composeRule.onNodeWithTag("composer_templates")
            strip.assertIsDisplayed()
            send.performClick()
            drainOutbox()
            assertEquals("first", submitted)
            assertTrue(draft.busy)
            field.assertIsEnabled().assertIsFocused().performTextInput("next")
            strip.assertDoesNotExist()
            field.assertTextContains("next")
            send.assertIsNotEnabled()
            val schedule = composeRule.onNodeWithContentDescription("Schedule message")
            schedule.assertIsNotEnabled()
            release.complete(Unit)
            drainOutbox()
            assertEquals(false, draft.busy)
            field.assertIsEnabled().assertIsFocused().assertTextContains("next")
            strip.assertIsDisplayed()
            send.assertIsEnabled()
            schedule.assertIsEnabled()
            composeRule.runOnIdle { draft.flush() }
            val stored = scope.async { locked { dao.draft(draft.key)?.body } }
            drainOutbox()
            assertEquals("next", stored.getCompleted())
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

    private fun cards(vararg ids: Int) = ids.mapIndexed { i, id ->
        SimCard(id, i, "Card $id", null, null, null, false)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun simChoiceChangesSmsAndPictureAndNewScheduleButNotExistingSchedule() {
        val sender = FakeSmsSender().apply { result = Uri.parse("content://sms/9") }
        val mms = FakeMmsSender()
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(7)
        withScheduleScreen(sender = sender, mms = mms, sims = FakeSimRepository(cards(7, 9)),
            history = listOf(message(1, 1000).copy(subscriptionId = 9))) { model ->
            composeRule.onNodeWithTag("composer_sim").assertTextContains("SIM 2 · Card 9").performClick()
            composeRule.onNodeWithText("SIM 1 · Card 7").performClick()
            val field = composeRule.onNodeWithTag("composer_input")
            field.performTextInput(" test ")
            composeRule.onNodeWithTag("composer_send").performClick()
            drainOutbox()
            assertEquals(listOf(7), sender.subscriptions)
            assertEquals("test", sender.sent.single().second)
            val composer = requireNotNull(model.composer)
            val old = ScheduledSms("key", "123", "old", 2_000, 9, "test-installation", 42)
            val result = scope.async {
                Triple(composer.choices(null), composer.choices(old),
                    composer.choices(old.copy(state = ScheduleState.RESTORED)))
            }
            drainOutbox()
            val (newChoice, existing, restored) = result.getCompleted()
            assertNull(restored.second)
            assertEquals(2, newChoice.first.size)
            assertEquals(7, newChoice.second)
            assertEquals(9, existing.second)
            composeRule.runOnIdle { model.onAttachImage(Uri.parse("content://picked/photo")) }
            composeRule.onNodeWithTag("composer_send").performClick()
            drainOutbox()
            assertEquals(7, mms.sent.single().subscriptionId)
        }
    }

    @Test
    fun groupDefaultsToLatestOutgoingAndRespectsChanges() {
        val mms = FakeMmsSender()
        withScheduleScreen(listOf("123", "456"), sims = FakeSimRepository(cards(7, 9)), mms = mms,
            history = listOf(message(1, 0).copy(subscriptionId = 7),
                message(2, 1, incoming = false).copy(isMms = true, subscriptionId = 9))) {
            composeRule.onNodeWithTag("composer_sim").assertTextContains("SIM 2 · Card 9")
            composeRule.onNodeWithTag("composer_input").performTextInput("group")
            composeRule.onNodeWithTag("composer_send").performClick()
            drainOutbox()
            assertEquals(9, mms.sent.single().subscriptionId)
        }
    }

    @Test
    fun removedChoicePromptsBeforeTakingTheDraftAndRechecksOnConfirmation() {
        val sims = FakeSimRepository(cards(3, 5))
        val sms = FakeSmsSender().apply { result = Uri.parse("content://sms/9") }
        withScheduleScreen(sims = sims, sender = sms) {
            composeRule.onNodeWithTag("composer_sim").performClick()
            composeRule.onNodeWithText("SIM 2 · Card 5").performClick()
            sims.sims = cards(3, 7)
            val field = composeRule.onNodeWithTag("composer_input")
            field.performTextInput("kept")
            composeRule.onNodeWithTag("composer_send").performClick()
            drainOutbox()
            assertTrue(sms.sent.isEmpty())
            composeRule.onNodeWithText("Cancel").performClick()
            field.assertTextContains("kept")
            composeRule.onNodeWithTag("composer_send").performClick()
            drainOutbox()
            sims.sims = cards(8)
            composeRule.onNodeWithText("SIM 1 · Card 3").performClick()
            drainOutbox()
            assertEquals(listOf(8), sms.subscriptions)
            composeRule.onNodeWithTag("composer_sim").assertDoesNotExist()
        }
    }

    @Test
    fun retryUsesOriginalOrAsksAndDoesNotDeleteUntilReplacementExists() {
        val sims = FakeSimRepository(cards(3, 5))
        val sms = FakeSmsSender()
        val failed = message(11, 0, false, status = MessageStatus.FAILED).copy(subscriptionId = 5)
        withScheduleScreen(sims = sims, sender = sms, history = listOf(failed)) { model ->
            composeRule.onNodeWithTag("composer_sim").performClick()
            composeRule.onNodeWithText("SIM 1 · Card 3").performClick()
            composeRule.runOnIdle { model.onRetry(failed) }
            drainOutbox()
            assertEquals(listOf(5), sms.subscriptions)
            assertTrue(sms.discarded.isEmpty())
            sims.sims = cards(3, 8)
            composeRule.runOnIdle { model.onRetry(failed) }
            drainOutbox()
            assertTrue(sms.discarded.isEmpty())
            sms.result = Uri.parse("content://sms/12")
            composeRule.onNodeWithText("SIM 2 · Card 8").performClick()
            drainOutbox()
            assertEquals(listOf(5, 8), sms.subscriptions)
            assertEquals(listOf(11L), sms.discarded)
        }
    }

    @Test
    fun defaultOnlyAppliesToAnUnchosenNewConversation() {
        val active = cards(3, 7)
        assertEquals(7, initialSim(active, null, 7))
        assertEquals(7, initialSim(active, 5, 7))
        assertEquals(3, initialSim(active, 3, 7))
        assertNull(initialSim(active, 5, -1))
        assertEquals(3, initialSim(cards(3), 5, -1))
    }

    @Test
    fun singleSimIsInvisibleAndReplacesTheRemovedOriginal() {
        val sms = FakeSmsSender()
        val failed = message(5, 0, false, status = MessageStatus.FAILED)
        withScheduleScreen(sims = FakeSimRepository(cards(4)), sender = sms, history = listOf(failed)) { model ->
            composeRule.onNodeWithTag("composer_sim").assertDoesNotExist()
            composeRule.runOnIdle { model.onRetry(failed) }
            drainOutbox()
            assertEquals(listOf(4), sms.subscriptions)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun toolbarDeleteKeepsDraftOnCancelThenDeletesItOnConfirmation() = withScheduleScreen { model ->
        val field = composeRule.onNodeWithTag("composer_input")
        field.performTextInput("keep this")
        val draft = requireNotNull(model.composer).draft
        val key = draft.key
        composeRule.runOnIdle { draft.flush() }
        drainOutbox()
        val trash = composeRule.onNodeWithContentDescription("Delete conversation")
        trash.performClick()
        drainOutbox()
        composeRule.onNodeWithText("Cancel").performClick()
        field.assertTextContains("keep this")
        val before = scope.async { dao.draft(key)?.body }
        drainOutbox()
        assertEquals("keep this", before.getCompleted())
        trash.performClick()
        drainOutbox()
        composeRule.onNodeWithText("Delete").performClick()
        drainOutbox()
        val after = scope.async { dao.draft(key) }
        drainOutbox()
        assertNull(after.getCompleted())
        assertEquals("", draft.value.text)
    }

    @Test
    fun capturedPhotoIsRetainedOnFailedStartAndRemovedWhenMmsOwnsTheBytes() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = File(app.cacheDir, "mms/camera")
        val cameraScope = CoroutineScope(SupervisorJob() + outboxDispatcher)
        val camera = CameraPhotos(dir, SavedStateHandle(), cameraScope, outboxDispatcher) { Uri.fromFile(it) }
        val mms = FakeMmsSender()
        try {
            withScheduleScreen(mms = mms, camera = camera) { model ->
                var output: Uri? = null
                composeRule.runOnIdle { model.viewModelScope.launch { output = model.beginCapture() } }
                drainOutbox()
                val shot = File(requireNotNull(output?.path))
                shot.writeBytes(byteArrayOf(1))
                composeRule.runOnIdle { model.captureResult(true) }
                drainOutbox()
                composeRule.onNodeWithTag("attachment_remove").assertIsDisplayed()
                val send = composeRule.onNodeWithTag("composer_send")
                send.performClick()
                drainOutbox()
                assertEquals(output, mms.sent.single().imageUri)
                assertEquals(output, model.currentAttachment())
                assertTrue(shot.exists())
                composeRule.onNodeWithText("OK").performClick()
                mms.result = Uri.parse("content://mms/13")
                send.performClick()
                drainOutbox()
                assertEquals(2, mms.sent.size)
                assertNull(model.currentAttachment())
                assertTrue(!shot.exists())
            }
        } finally {
            camera.close()
            outboxDispatcher.scheduler.runCurrent()
            cameraScope.cancel()
        }
    }

    @Test
    fun noDefaultAsksAndAGroupUsesTheSelectedSim() {
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(-1)
        val mms = FakeMmsSender()
        withScheduleScreen(listOf("123", "456"), sims = FakeSimRepository(cards(7, 9)), mms = mms) {
            composeRule.onNodeWithTag("composer_input").performTextInput("hello")
            composeRule.onNodeWithTag("composer_send").performClick()
            drainOutbox()
            assertTrue(mms.sent.isEmpty())
            composeRule.onNodeWithText("SIM 2 · Card 9").performClick()
            drainOutbox()
            assertEquals(9, mms.sent.single().subscriptionId)
        }
    }

    @Test
    fun schedulingShowsBothCardsWithTheComposerChoiceEvenWithASystemDefault() {
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(7)
        withScheduleScreen(sims = FakeSimRepository(cards(7, 9)), exact = true) {
            composeRule.onNodeWithTag("composer_sim").performClick()
            composeRule.onNodeWithText("SIM 2 · Card 9").performClick()
            composeRule.onNodeWithTag("composer_input").performTextInput("later")
            composeRule.onNodeWithContentDescription("Schedule message").performClick()
            drainOutbox()
            composeRule.onNodeWithText("Choose time").performClick()
            composeRule.onNodeWithText("OK").performClick()
            composeRule.onNode(hasText("SIM 2 · Card 9") and hasAnyAncestor(isDialog())).assertIsSelected()
            composeRule.onNodeWithText("SIM 1 · Card 7").performClick().assertIsSelected()
            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.onNodeWithTag("composer_sim").assertTextContains("SIM 2 · Card 9")
        }
    }
}
