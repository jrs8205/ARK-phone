package org.jarsi.arkphone.ui.conversation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.data.MessageTemplate
import androidx.compose.ui.text.TextRange
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationLayoutTest {
    @get:Rule val compose = createComposeRule()
    private val title = "A very long name that needs ellipsizing even on a large screen"
    private val state = mutableStateOf(ConversationUiState(loading = false, address = "123", title = title))
    private val scale = mutableStateOf(1f)
    private val simName = mutableStateOf<String?>(null)
    private var deletes = 0
    private var picks = 0
    private var shots = 0

    private fun open(camera: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.value)) {
                ConversationContent(state.value, {}, {}, {}, {}, { deletes++ },
                    scheduleEligible = true, onPickImage = { picks++ },
                    onTakePhoto = if (camera) ({ shots++ }) else null,
                    sims = listOf(3, 5).mapIndexed { i, id -> SimCard(id, i, simName.value, null, null, null, false) },
                    selectedSim = 3)
            }
        }
    }

    private fun verifyTitle(wide: Boolean) {
        open()
        for (size in listOf(1f, 2f)) {
            compose.runOnIdle { scale.value = size }
            val nodes = listOf("Call", "Delete conversation", "More options").map {
                compose.onNodeWithContentDescription(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            }
            val text = compose.onNodeWithText(title, useUnmergedTree = true)
            val layout = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertEquals(1, layout.single().lineCount)
            assertTrue(layout.single().isLineEllipsized(0))
            val bounds = text.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.width > 0 && bounds.right <= nodes[0].left)
            assertTrue(nodes.zipWithNext().all { (a, b) -> a.right <= b.left })
            val target = with(compose.density) { 48.dp.toPx() }
            nodes.forEach {
                assertEquals(target, it.width, 1f)
                assertEquals(target, it.height, 1f)
            }
            if (wide && size == 1f) compose.onNodeWithTag("conversation_avatar").assertIsDisplayed()
            if (!wide && size == 2f) compose.onNodeWithTag("conversation_avatar").assertDoesNotExist()
        }
    }

    @Test @Config(qualifiers = "w320dp-h800dp") fun title320() = verifyTitle(false)
    @Test @Config(qualifiers = "w360dp-h800dp") fun title360() = verifyTitle(false)
    @Test @Config(qualifiers = "w412dp-h800dp") fun title412() = verifyTitle(true)

    @Test
    fun senderIdAndGroupKeepTrashWithoutCallAndBothDeletePathsConfirm() {
        state.value = state.value.copy(address = "Bank123")
        open()
        compose.onNodeWithContentDescription("Call").assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete conversation").performClick()
        compose.onNodeWithText("Delete conversation?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0, deletes)
        compose.runOnIdle { state.value = state.value.copy(address = null, isGroup = true) }
        compose.onNodeWithContentDescription("Call").assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete conversation").assertIsDisplayed()
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Delete conversation").performClick()
        compose.onNodeWithText("Delete conversation?").assertExists()
        compose.onNodeWithText("Delete").performClick()
        compose.runOnIdle { assertEquals(1, deletes) }
    }

    private fun verifyCounter() {
        scale.value = 2f
        open()
        val field = compose.onNodeWithTag("composer_input")
        fun positions() = listOf(field, compose.onNodeWithContentDescription("Schedule message"),
            compose.onNodeWithTag("composer_send")).map { it.fetchSemanticsNode().boundsInRoot }
        field.performTextInput("a".repeat(149) + "   ")
        compose.onNodeWithTag("sms_count").assertDoesNotExist()
        val before = positions()
        field.performTextReplacement("  " + "a".repeat(150) + "   ")
        compose.onNodeWithTag("sms_count").assertIsDisplayed()
            .assertContentDescriptionEquals("10 characters left. The message has 1 part.")
        assertEquals(before, positions())
        field.performTextReplacement("a".repeat(161))
        compose.onNodeWithTag("sms_count").assertContentDescriptionEquals("145 characters left. The message has 2 parts.")
        assertEquals(before, positions())
        val counter = compose.onNodeWithTag("sms_count")
        val countBounds = counter.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("composer_sim").assertTextEquals("SIM 1")
        val longName = "A very long SIM name that cannot fit next to the multipart counter"
        compose.runOnIdle { simName.value = longName }
        val label = compose.onNodeWithText("SIM 1 · $longName", useUnmergedTree = true)
        val layout = mutableListOf<TextLayoutResult>()
        label.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertEquals(1, layout.single().lineCount)
        assertTrue(layout.single().isLineEllipsized(0))
        val sim = compose.onNodeWithTag("composer_sim").fetchSemanticsNode().boundsInRoot
        assertTrue(sim.right <= countBounds.left)
        assertEquals(countBounds, counter.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        assertTrue(countBounds.right <= compose.onRoot().fetchSemanticsNode().boundsInRoot.right)
        assertEquals(before, positions())
        field.performTextReplacement("^".repeat(79) + "a")
        compose.onNodeWithTag("sms_count").assertContentDescriptionEquals("1 character left. The message has 1 part.")
        field.performTextReplacement("ж".repeat(60))
        compose.onNodeWithTag("sms_count").assertContentDescriptionEquals("10 characters left. The message has 1 part.")
        compose.runOnIdle { state.value = state.value.copy(attachedImageUri = "content://picked/image") }
        compose.onNodeWithTag("sms_count").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(attachedImageUri = null, address = null, isGroup = true) }
        compose.onNodeWithTag("sms_count").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "w200dp-h800dp") fun counter200() = verifyCounter()
    @Test @Config(qualifiers = "w280dp-h800dp") fun counter280() = verifyCounter()

    @Test
    fun insertingTemplatesPreservesTheSelectionAndDoesNotSend() {
        val rows = mutableStateOf(emptyList<MessageTemplate>())
        compose.setContent {
            ConversationContent(state.value, {}, {}, {}, {}, {}, onSendText = { fail("unexpected send") },
                initialComposerText = "abcd", templates = rows.value)
        }
        compose.onNodeWithContentDescription("Message templates").assertDoesNotExist()
        compose.runOnIdle { rows.value = listOf(MessageTemplate("1", "Trip", "Å🙂")) }
        val field = compose.onNodeWithTag("composer_input")
        fun insert(selection: TextRange, expected: String, cursor: Int) {
            field.performTextInputSelection(selection)
            compose.onNodeWithContentDescription("Message templates").performClick()
            compose.onNodeWithText("Trip").performClick()
            field.assertTextEquals(expected)
            assertEquals(TextRange(cursor), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        insert(TextRange(1), "a Å🙂bcd", 5)
        insert(TextRange(7, 5), "a Å🙂bc Å🙂d", 11)
    }

    @Test
    fun templateSpacingDependsOnTheCharacterBeforeTheCursor() {
        compose.setContent {
            ConversationContent(state.value, {}, {}, {}, {}, {},
                templates = listOf(MessageTemplate("1", "Trip", "Olen tulossa.")))
        }
        val field = compose.onNodeWithTag("composer_input")
        fun insert(before: String, position: Int, expected: String, cursor: Int) {
            field.performTextReplacement(before)
            field.performTextInputSelection(TextRange(position))
            compose.onNodeWithContentDescription("Message templates").performClick()
            compose.onNodeWithText("Trip").performClick()
            field.assertTextEquals(expected)
            assertEquals(TextRange(cursor), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        insert("", 0, "Olen tulossa.", 13)
        insert("End", 0, "Olen tulossa.End", 13)
        insert("A\nB", 2, "A\nOlen tulossa.B", 15)
        insert("A ", 2, "A Olen tulossa.", 15)
        insert("A.", 2, "A. Olen tulossa.", 16)
    }

    @Test
    fun pickerRemainsDirectWhenNoCameraCanHandleCapture() {
        open()
        compose.onNodeWithTag("composer_attach").performClick()
        compose.runOnIdle { assertEquals(1, picks) }
        compose.onNodeWithText("Take a photo").assertDoesNotExist()
    }

    @Test
    fun attachOffersBothChoicesWhenCaptureIsAvailable() {
        open(camera = true)
        compose.onNodeWithTag("composer_attach").performClick()
        compose.onNodeWithText("Take a photo").performClick()
        compose.onNodeWithTag("composer_attach").performClick()
        compose.onNodeWithText("Choose a picture").performClick()
        compose.runOnIdle { assertEquals(1, picks); assertEquals(1, shots) }
    }
}
