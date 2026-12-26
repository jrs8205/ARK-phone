package org.jarsi.arkphone.ui.detail

import android.app.Application
import android.content.ContentUris
import android.content.Intent
import android.content.res.Configuration
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Intents.Insert
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Locale
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.data.model.CallType
import org.jarsi.arkphone.data.model.ContactAppAction
import org.jarsi.arkphone.data.model.ContactMatch
import org.jarsi.arkphone.telecom.ChatLink
import org.jarsi.arkphone.telecom.voipCallMime
import org.jarsi.arkphone.ui.contactcard.ContactCardActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CallDetailContentTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun entry(id: Long, source: CallSource = CallSource.PHONE) = CallLogEntry(
        id = id,
        number = "0401234567",
        displayName = null,
        type = CallType.INCOMING,
        timestampMillis = 1_720_000_000_000 + id,
        durationSeconds = 60,
        source = source,
    )

    private fun uiState(
        blocked: Boolean = false,
        canBlock: Boolean = true,
        entries: List<CallLogEntry> = listOf(entry(1), entry(2, CallSource.WHATSAPP)),
    ) = CallDetailUiState(
        number = "0401234567",
        displayName = "Alice",
        photoUri = null,
        blocked = blocked,
        canBlock = canBlock,
        entries = entries,
        loading = false,
    )

    private fun setContent(
        uiState: CallDetailUiState,
        onCopyNumber: () -> Unit = {},
        onToggleBlocked: () -> Unit = {},
        onDeleteHistory: () -> Unit = {},
        onWhatsAppCall: () -> Unit = {},
        links: List<ChatLink> = emptyList(),
    ) {
        composeRule.setContent {
            CallDetailContent(
                uiState = uiState,
                onBack = {},
                onCall = {},
                onMessage = {},
                onCopyNumber = onCopyNumber,
                onEditBeforeCall = {},
                onToggleBlocked = onToggleBlocked,
                onDeleteHistory = onDeleteHistory,
                onWhatsAppCall = onWhatsAppCall,
                chatLinks = links,
            )
        }
    }

    @Test
    @Config(qualifiers = "de-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowGermanActionsWrapWithoutClippingAtDoubleFontSize() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                CallDetailContent(uiState(), {}, {}, {}, {}, {}, {}, {})
            }
        }
        val screen = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        assertEquals(with(composeRule.density) { 320.dp.toPx() }, screen.width, 1f)
        val bounds = listOf("Anrufen", "Nachricht", "WhatsApp").map { label ->
            val text = composeRule.onNodeWithText(label, useUnmergedTree = true)
            val results = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val layout = results.single()
            // Check the actual line. The paragraph can report overflow in a
            // wrapping layout even when the complete line fits its text box.
            assertEquals(1, layout.lineCount)
            assertEquals(label.length, layout.getLineEnd(0))
            assertTrue(label, layout.multiParagraph.maxIntrinsicWidth <= layout.size.width)
            assertTrue(label, layout.getLineRight(0) <= layout.size.width)
            assertTrue(label, layout.getLineBottom(0) <= layout.size.height)
            composeRule.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.also {
                assertTrue(label, it.left >= screen.left && it.right <= screen.right)
                assertTrue(label, it.width >= layout.size.width + with(composeRule.density) { 32.dp.toPx() } - 1)
            }
        }
        assertTrue(bounds[0].bottom <= bounds[1].top)
        assertTrue(bounds[1].bottom <= bounds[2].top)
        assertEquals(bounds[1].height, bounds[2].height, 1f)
        bounds.forEach { assertEquals(screen.center.x, it.center.x, 1f) }
    }

    @Test
    fun aWhatsAppNumberAloneOffersTheFullNumberActionsAndMenu() {
        val only = entry(1, CallSource.WHATSAPP)
        setContent(uiState(entries = listOf(only)).copy(displayName = null))
        composeRule.onNodeWithText("Call").assertIsDisplayed()
        composeRule.onNodeWithText("Message").assertIsDisplayed()
        composeRule.onNode(hasText("WhatsApp") and hasContentDescription("Call on WhatsApp")).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("More options").performClick()
        for (item in listOf("Add to contacts", "Copy number", "Edit number before call", "Block number", "Delete history")) {
            composeRule.onNodeWithText(item).assertIsDisplayed()
        }
    }

    @Test
    fun businessVoiceRowWithoutHistoryMovesToTheButtonAndOpensItsDataRow() {
        val voice = ContactAppAction(52, voipCallMime("com.whatsapp.w4b"), "Business voice",
            whatsAppNumber = "358401234567")
        val other = voice.copy(dataId = 53, label = "Other number", whatsAppNumber = "358401234568")
        val video = voice.copy(dataId = 54, label = "Video", mimeType = voice.mimeType.replace("voip", "video"))
        val chat = voice.copy(dataId = 55, label = "Chat", mimeType = voice.mimeType.replace("voip.call", "profile"))
        setContent(uiState(entries = emptyList()).copy(
            contact = ContactMatch("Alice", null, 9), appActions = listOf(voice, other, video, chat),
        ), onWhatsAppCall = { error("Expected direct action") })
        composeRule.onNodeWithText(voice.label).assertDoesNotExist()
        for (row in listOf(other, video, chat)) composeRule.onNodeWithText(row.label).assertExists()
        assertDirectCall(voice)
    }

    @Test
    fun historyAndBothVariantsGiveOneButtonPreferringPersonalWhatsApp() {
        val personal = ContactAppAction(72, voipCallMime("com.whatsapp"), "Voice", whatsAppNumber = "358401234567")
        val business = personal.copy(dataId = 73, label = "Business voice", mimeType = voipCallMime("com.whatsapp.w4b"))
        setContent(uiState().copy(contact = ContactMatch("Alice", null, 9), appActions = listOf(business, personal)),
            onWhatsAppCall = { error("Expected direct action") })
        composeRule.onNodeWithText(personal.label).assertDoesNotExist()
        composeRule.onNodeWithText(business.label).assertDoesNotExist()
        composeRule.onNodeWithText("Connected apps").assertDoesNotExist()
        assertDirectCall(personal)
    }

    private fun assertDirectCall(action: ContactAppAction) {
        composeRule.onAllNodesWithContentDescription("Call on WhatsApp").assertCountEquals(1)
        composeRule.onNodeWithContentDescription("Call on WhatsApp").performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(ContentUris.withAppendedId(Data.CONTENT_URI, action.dataId), intent.data)
        assertEquals(action.mimeType, intent.type)
    }

    @Test
    fun whatsAppHistoryShowsTheWhatsAppCallButton() {
        var calls = 0
        setContent(uiState(), onWhatsAppCall = { calls++ })
        composeRule.onNodeWithContentDescription("Call on WhatsApp").performClick()
        assertEquals(1, calls)
    }

    @Test
    fun withoutWhatsAppHistoryThereIsNoWhatsAppButton() {
        setContent(uiState(entries = listOf(entry(1))))
        composeRule.onAllNodesWithContentDescription("Call on WhatsApp").assertCountEquals(0)
    }

    @Test
    fun showsHeaderStatsAndWhatsAppLabel() {
        setContent(uiState())
        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        composeRule.onNodeWithText("Statistics").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Talk time").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("2 min 0 s").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Incoming call · WhatsApp").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun menuOffersActionsAndCopyReports() {
        var copied = false
        setContent(uiState(), onCopyNumber = { copied = true })
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Edit number before call").assertIsDisplayed()
        composeRule.onNodeWithText("Block number").assertIsDisplayed()
        composeRule.onNodeWithText("Copy number").performClick()
        assertTrue(copied)
    }

    @Test
    fun blockedStateShowsBadgeAndUnblockItem() {
        setContent(uiState(blocked = true))
        composeRule.onNodeWithText("Blocked").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Unblock number").assertIsDisplayed()
    }

    @Test
    fun deleteAsksForConfirmationBeforeReporting() {
        var deletes = 0
        setContent(uiState(), onDeleteHistory = { deletes++ })
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Delete history").performClick()
        assertEquals(0, deletes)
        composeRule.onNodeWithText("Delete call history?").assertIsDisplayed()
        composeRule.onNodeWithText("Delete").performClick()
        assertEquals(1, deletes)
    }

    @Test
    fun cachedDisplayNameDoesNotTurnAddIntoEdit() {
        setContent(uiState())
        composeRule.onNodeWithText("Search the web").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Add to contacts").assertIsDisplayed()
        composeRule.onNodeWithText("Show contact").assertDoesNotExist()
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
        composeRule.onNodeWithText("Add to contacts").performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_INSERT_OR_EDIT, intent.action)
        assertEquals("0401234567", intent.getStringExtra(Insert.PHONE))
    }

    @Test
    fun savedCallerOpensTheLocalCardFromAboveEdit() {
        setContent(uiState().copy(contact = ContactMatch("Alice", null, 47)))
        composeRule.onNodeWithText("Search the web").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("More options").performClick()
        val show = composeRule.onNodeWithText("Show contact").assertIsDisplayed()
        val edit = composeRule.onNodeWithText("Edit contact").assertIsDisplayed()
        assertTrue(show.fetchSemanticsNode().boundsInRoot.bottom <= edit.fetchSemanticsNode().boundsInRoot.top)
        show.performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(ContactCardActivity::class.java.name, intent.component?.className)
        assertEquals(47L, intent.getLongExtra("org.jarsi.arkphone.extra.CONTACT_ID", -1))
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
    }

    @Test
    fun pendingCallerLookupCannotShowAnOldContact() {
        setContent(uiState().copy(contactPending = true, contact = ContactMatch("Previous", null, 8)))
        composeRule.onNodeWithText("Search the web").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Show contact").assertDoesNotExist()
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
    }

    @Test
    fun savedContactShowsEditAndRecognizedRowsOnly() {
        val action = ContactAppAction(8, "vnd.android.cursor.item/vnd.example", "Chat with Alice")
        setContent(uiState().copy(contact = ContactMatch("Alice", null, 9), appActions = listOf(action)))
        composeRule.onNodeWithText("Chat with Alice").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Open chat in").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Edit contact").assertIsDisplayed()
        composeRule.onNodeWithText("Add to contacts").assertDoesNotExist()
    }

    @Test
    fun nameOnlyWhatsAppCallerKeepsCallbackWithoutNumberActions() {
        val only = entry(1, CallSource.WHATSAPP).copy(number = "", displayName = "Alice")
        var calls = 0
        setContent(uiState(entries = listOf(only), canBlock = false).copy(number = ""), onWhatsAppCall = { calls++ })
        val button = composeRule.onNode(hasText("WhatsApp") and hasContentDescription("Call on WhatsApp"))
        assertEquals(composeRule.onRoot().fetchSemanticsNode().boundsInRoot.center.x,
            button.fetchSemanticsNode().boundsInRoot.center.x, 1f)
        button.assertIsDisplayed().performClick()
        assertEquals(1, calls)
        composeRule.onNodeWithText("Call").assertDoesNotExist()
        composeRule.onNodeWithText("Message").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Show contact").assertDoesNotExist()
        composeRule.onNodeWithText("Add to contacts").assertDoesNotExist()
        composeRule.onNodeWithText("Edit contact").assertDoesNotExist()
    }

    @Test
    fun unknownRecipientShowsNeutralInstalledLinksEvenWithCallback() {
        val link = ChatLink("com.whatsapp", android.net.Uri.parse("https://wa.me/358401234567"), "WhatsApp")
        var calls = 0
        setContent(uiState(entries = listOf(entry(1, CallSource.WHATSAPP))).copy(displayName = null),
            links = listOf(link), onWhatsAppCall = { calls++ })
        val voice = hasContentDescription("Call on WhatsApp")
        composeRule.onNode(hasText("WhatsApp") and voice).performClick()
        assertEquals(1, calls)
        composeRule.onNodeWithText("Open chat in").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Connected apps").assertDoesNotExist()
        composeRule.onNode(hasText("WhatsApp") and !voice).performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, calls)
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(link.packageName, intent.`package`)
        assertEquals(link.uri, intent.data)
    }

    @Test
    fun slashNumberShowsEditAndRecognizedRowsOnly() {
        val action = ContactAppAction(8, "vnd.android.cursor.item/vnd.example", "Chat with Alice")
        setContent(uiState().copy(number = "030/1234567", contact = ContactMatch("Alice", null, 9), appActions = listOf(action)))
        composeRule.onNodeWithText("Chat with Alice").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Open chat in").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Show contact").assertIsDisplayed()
        composeRule.onNodeWithText("Edit contact").assertIsDisplayed()
        composeRule.onNodeWithText("Add to contacts").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun webActionShowsItsWholeLabelInAllLanguagesAtDoubleFontSize() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        fun resourcesFor(tag: String) = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) },
        ).resources
        val resources = mutableStateOf(resourcesFor("en"))
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
                LocalResources provides resources.value,
            ) {
                CallDetailContent(uiState(), {}, {}, {}, {}, {}, {}, {})
            }
        }
        val screen = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        assertEquals(with(composeRule.density) { 320.dp.toPx() }, screen.width, 1f)
        val overflows = mutableListOf<String>()
        for (tag in listOf("en", "fi", "sv", "de", "fr", "es", "et", "ru", "pt", "it", "pl")) {
            val localized = resourcesFor(tag)
            composeRule.runOnIdle { resources.value = localized }
            val label = localized.getString(R.string.search_number_web)
            val button = composeRule.onNodeWithText(label).performScrollTo().assertIsDisplayed()
            val bounds = button.fetchSemanticsNode().boundsInRoot
            val results = mutableListOf<TextLayoutResult>()
            composeRule.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val layout = results.single()
            assertEquals(label, label.length, layout.getLineEnd(layout.lineCount - 1))
            for (line in 0 until layout.lineCount) {
                assertTrue(label, !layout.isLineEllipsized(line))
                val right = layout.getLineRight(line)
                val bottom = layout.getLineBottom(line)
                if (right > layout.size.width || bottom > layout.size.height) {
                    overflows += "$tag line $line ends at ($right, $bottom) in ${layout.size}"
                }
            }
            assertTrue(label, bounds.left >= screen.left && bounds.right <= screen.right)
            assertTrue(label, bounds.width >= layout.size.width + with(composeRule.density) { 32.dp.toPx() } - 1)
        }
        assertTrue(overflows.joinToString(), overflows.isEmpty())
    }

    @Test fun labelledWebActionStillAsksBeforeSearching() {
        setContent(uiState())
        composeRule.onNodeWithText("Search the web").performScrollTo().performClick()
        composeRule.onNodeWithText("Search the web for 0401234567?", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals(null, shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity)
    }
}
