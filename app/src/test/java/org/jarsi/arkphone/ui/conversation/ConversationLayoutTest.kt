package org.jarsi.arkphone.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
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

    private val templates get() = compose.onNodeWithTag("composer_templates")
    private fun chip(title: String) = compose.onNode(hasText(title) and hasAnyAncestor(hasTestTag("composer_templates")))
    private fun card(title: String) =
        compose.onNode(hasText(title) and hasClickAction() and !hasAnyAncestor(hasTestTag("composer_templates")))

    private fun SemanticsNodeInteraction.selectRange(range: TextRange) {
        // performTextInputSelection sorts the endpoints, losing the direction of a backwards selection.
        performSemanticsAction(SemanticsActions.SetSelection) { assertTrue(it(range.start, range.end, false)) }
        assertEquals(range, fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test
    fun templatesFollowFieldFocusEvenWhenTheyArriveLateOrBecomeUnavailable() {
        val trip = listOf(MessageTemplate("1", "Trip", "Å🙂"))
        val rows = mutableStateOf(trip)
        lateinit var focus: FocusManager
        compose.setContent {
            focus = LocalFocusManager.current
            ConversationContent(state.value, {}, {}, {}, {}, {}, templates = rows.value)
        }
        val field = compose.onNodeWithTag("composer_input")
        field.assertIsNotFocused()
        templates.assertDoesNotExist()
        compose.onNodeWithContentDescription("Message templates").assertDoesNotExist()
        rows.value = emptyList()
        field.requestFocus()
        templates.assertDoesNotExist()
        rows.value = trip
        chip("Message templates").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithContentDescription("Message templates").assertDoesNotExist()
        field.performTextInput("first")
        chip("Trip").assertIsDisplayed()
        compose.runOnIdle { focus.clearFocus() }
        templates.assertDoesNotExist()
        field.requestFocus()
        chip("Message templates").performClick()
        card("Trip").assertExists()
        state.value = state.value.copy(canSend = false)
        templates.assertDoesNotExist()
        card("Trip").assertDoesNotExist()
        field.assertIsNotEnabled().assertTextEquals("first")
        state.value = state.value.copy(canSend = true)
        field.assertIsNotFocused()
        templates.assertDoesNotExist()
        field.requestFocus()
        chip("Trip").assertIsDisplayed()
        rows.value = emptyList()
        templates.assertDoesNotExist()
        field.assertIsFocused()
    }

    @Test
    fun insertingTemplatesPreservesTheSelectionAndDoesNotSend() {
        val rows = mutableStateOf(emptyList<MessageTemplate>())
        compose.setContent {
            ConversationContent(state.value, {}, {}, {}, {}, {}, onSendText = { fail("unexpected send") },
                initialComposerText = "abcd", templates = rows.value)
        }
        compose.onNodeWithContentDescription("Message templates").assertDoesNotExist()
        val field = compose.onNodeWithTag("composer_input")
        field.requestFocus()
        compose.runOnIdle { rows.value = listOf(MessageTemplate("1", "Trip", "Å🙂")) }
        fun insert(selection: TextRange, expected: String, cursor: Int) {
            field.selectRange(selection)
            chip("Message templates").performClick()
            card("Trip").performClick()
            field.assertIsFocused().assertTextEquals(expected)
            templates.assertIsDisplayed()
            assertEquals(TextRange(cursor), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        insert(TextRange(1), "a Å🙂bcd", 5)
        insert(TextRange(7, 5), "a Å🙂bc Å🙂d", 11)
        field.performTextInput("!")
        field.assertTextEquals("a Å🙂bc Å🙂!d")
    }

    @Test
    fun templateSpacingDependsOnTheCharacterBeforeTheCursor() {
        compose.setContent {
            ConversationContent(state.value, {}, {}, {}, {}, {},
                templates = listOf(MessageTemplate("1", "Trip", "Olen tulossa.")))
        }
        val field = compose.onNodeWithTag("composer_input")
        field.requestFocus()
        fun insert(before: String, position: Int, expected: String, cursor: Int) {
            for (direct in listOf(true, false)) {
                field.performTextReplacement(before)
                field.performTextInputSelection(TextRange(position))
                if (direct) chip("Trip").performTouchInput { click() }
                else {
                    chip("Message templates").performClick()
                    card("Trip").performClick()
                }
                field.assertIsFocused().assertTextEquals(expected)
                assertEquals(TextRange(cursor), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            }
        }
        insert("", 0, "Olen tulossa.", 13)
        insert("End", 0, "Olen tulossa.End", 13)
        insert("A\nB", 2, "A\nOlen tulossa.B", 15)
        insert("A ", 2, "A Olen tulossa.", 15)
        insert("A.", 2, "A. Olen tulossa.", 16)
        insert("ABC", 1, "A Olen tulossa.BC", 15)
    }

    @Test
    fun cardsReturnFocusOnceAndOnlyWhenTheConversationWindowIsBack() {
        val active = mutableStateOf(true)
        val window = object : WindowInfo {
            override val isWindowFocused: Boolean get() = active.value
        }
        lateinit var focus: FocusManager
        compose.setContent {
            focus = LocalFocusManager.current
            CompositionLocalProvider(LocalWindowInfo provides window) {
                ConversationContent(state.value, {}, {}, {}, {}, {},
                    templates = listOf(MessageTemplate("1", "Trip", "On my way")))
            }
        }
        val field = compose.onNodeWithTag("composer_input")
        field.requestFocus()
        for (choose in listOf(false, true)) {
            chip("Message templates").performClick()
            compose.runOnIdle {
                active.value = false
                focus.clearFocus()
            }
            templates.assertDoesNotExist()
            card("Trip").assertIsDisplayed()
            if (choose) card("Trip").performClick() else dismissCards()
            field.assertIsNotFocused()
            active.value = true
            field.assertIsFocused()
            chip("Trip").assertIsDisplayed()
        }
        field.assertTextEquals("On my way")
        compose.runOnIdle { focus.clearFocus() }
        field.assertIsNotFocused()
    }

    private fun dismissCards() {
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        card("Trip").assertDoesNotExist()
    }

    @Test
    fun dismissingCardsPreservesTheReversedSelectionAndRepeatedTapsInsertVerbatim() {
        val body = "  Trip\n🙂  "
        compose.setContent {
            ConversationContent(state.value, {}, {}, {}, {}, {}, initialComposerText = "abcd",
                templates = listOf(MessageTemplate("1", "Trip", body)), onSendText = { fail("unexpected send") })
        }
        val field = compose.onNodeWithTag("composer_input")
        val selection = TextRange(3, 1)
        field.requestFocus().selectRange(selection)
        chip("Message templates").performTouchInput { click() }
        card("Trip").assertIsDisplayed()
        dismissCards()
        field.assertIsFocused().assertTextEquals("abcd")
        assertEquals(selection, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        repeat(2) { chip("Trip").performTouchInput { click() } }
        field.assertIsFocused().assertTextEquals("abc " + body.repeat(2) + "d")
        assertEquals(TextRange(4 + 2 * body.length), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test @Config(qualifiers = "w411dp-h914dp")
    fun normalComposerStillGrowsToFiveLinesWithTemplates() {
        compose.setContent {
            ConversationContent(state.value, {}, {}, {}, {}, {}, templates = listOf(MessageTemplate("1", "Trip", "A")))
        }
        val field = compose.onNodeWithTag("composer_input")
        field.requestFocus()
        fun height(lines: Int): androidx.compose.ui.unit.Dp {
            field.performTextReplacement(List(lines) { "Line" }.joinToString("\n"))
            val bounds = field.assertIsFocused().getUnclippedBoundsInRoot()
            return bounds.bottom - bounds.top
        }
        val four = height(4)
        val five = height(5)
        assertTrue(five > four)
        assertEquals(five, height(6))
        templates.assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w320dp-h568dp")
    fun fiftyTemplatesScrollInOrderAndKeepSingleLineTitlesAndFullText() {
        val rows = List(50) { MessageTemplate("id-$it", "Trip", "body $it") }.toMutableList()
        rows[0] = MessageTemplate("0", "W".repeat(40), "first")
        rows[1] = MessageTemplate("1", "", "\r\n" + "W".repeat(975) + "\r\nlast line")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                ConversationContent(state.value, {}, {}, {}, {}, {}, templates = rows)
            }
        }
        val field = compose.onNodeWithTag("composer_input")
        field.requestFocus()
        chip("Message templates").assertHeightIsAtLeast(48.dp)
        for (index in 0..1) {
            templates.performScrollToIndex(index + 1)
            val label = rows[index].title
            val bounds = chip(label).assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
            assertTrue(bounds.right - bounds.left <= 224.dp)
            val layout = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertEquals(1, layout.single().lineCount)
            assertTrue(layout.single().isLineEllipsized(0))
        }
        chip(rows[1].title).performTouchInput { click() }
        field.assertTextEquals(rows[1].text)
        templates.performScrollToIndex(50)
        chip("Message templates").assertDoesNotExist()
        compose.onAllNodes(hasText("Trip") and hasAnyAncestor(hasTestTag("composer_templates")))
            .onLast().assertIsDisplayed().performTouchInput { click() }
        field.assertIsFocused().assertTextEquals(rows[1].text + " body 49")
        templates.performScrollToIndex(0)
        chip("Message templates").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w320dp-h568dp")
    fun templatesAndActionsFitAboveTheKeyboardWithLongTextAndAPicture() {
        val text = "Long line of text\n".repeat(14)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                // Reserve the bottom of the window for a keyboard. A real IME is a device check.
                Box(Modifier.fillMaxSize().padding(bottom = 260.dp).testTag("above_keyboard")) {
                    ConversationContent(state.value, {}, {}, {}, {}, {}, initialComposerText = text,
                        templates = listOf(MessageTemplate("1", "Trip", "hello")),
                        scheduleEligible = state.value.attachedImageUri == null,
                        sims = listOf(3, 5).mapIndexed { i, id -> SimCard(id, i, "Card $id", null, null, null, false) },
                        selectedSim = 3)
                }
            }
        }
        val field = compose.onNodeWithTag("composer_input")
        field.requestFocus()
        val area = compose.onNodeWithTag("above_keyboard").getUnclippedBoundsInRoot()
        val toolbar = compose.onNodeWithContentDescription("More options").getUnclippedBoundsInRoot()
        fun inside(node: SemanticsNodeInteraction) = node.assertIsDisplayed().getUnclippedBoundsInRoot().also {
            assertTrue("clipped: $it in $area", it.top >= toolbar.bottom && it.bottom <= area.bottom &&
                it.left >= area.left && it.right <= area.right)
        }
        for (image in listOf(null, "content://picked/image")) {
            state.value = state.value.copy(attachedImageUri = image)
            val sim = inside(compose.onNodeWithTag("composer_sim"))
            if (image == null) {
                inside(compose.onNodeWithTag("sms_count"))
                inside(compose.onNodeWithContentDescription("Schedule message"))
            } else {
                compose.onNodeWithTag("sms_count").assertDoesNotExist()
                inside(compose.onNodeWithTag("attachment_remove"))
            }
            val strip = inside(templates)
            val input = inside(field.assertIsFocused())
            assertTrue(sim.bottom <= strip.top && strip.bottom <= input.top)
            assertTrue(input.bottom - input.top >= 56.dp)
            inside(compose.onNodeWithTag("composer_attach").assertHeightIsAtLeast(48.dp))
            inside(compose.onNodeWithTag("composer_send").assertHeightIsAtLeast(48.dp))
            templates.performScrollToIndex(1)
            inside(chip("Trip"))
            templates.performScrollToIndex(0)
        }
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

    @Test @Config(qualifiers = "w411dp-h914dp")
    fun templateRowGapsAtNormalSize() = checkTemplateGaps(1f)

    @Test @Config(qualifiers = "w320dp-h568dp")
    fun templateRowGapsAtDoubleScale() = checkTemplateGaps(2f)

    private fun checkTemplateGaps(fontScale: Float) {
        val keyboard = mutableStateOf(0.dp)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                Box(Modifier.fillMaxSize().padding(bottom = keyboard.value)) {
                    ConversationContent(state.value, {}, {}, {}, {}, {}, initialComposerText = "a".repeat(150),
                        templates = listOf(MessageTemplate("1", "Trip", "On my way")),
                        sims = listOf(3, 5).mapIndexed { i, id -> SimCard(id, i, null, null, null, null, false) },
                        selectedSim = 3, scheduleEligible = true)
                }
            }
        }
        val field = compose.onNodeWithTag("composer_input")
        field.requestFocus()
        for (inset in listOf(0.dp, 260.dp, 0.dp)) {
            keyboard.value = inset
            val row = templates.assertIsDisplayed().getUnclippedBoundsInRoot()
            val input = field.assertIsFocused().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(12f, (input.top - row.bottom).value, 0.5f)
            for (tag in listOf("composer_sim", "sms_count")) {
                val above = compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("$tag touches templates", row.top - above.bottom >= 4.dp)
            }
        }
    }

    @Test @Config(qualifiers = "w320dp-h568dp")
    fun templateListLabelFitsAtDoubleScale() = checkListLabel("Message templates", 2f)

    @Test @Config(qualifiers = "es-w320dp-h568dp")
    fun templateListLabelFitsInSpanish() = checkListLabel("Plantillas de mensajes", 1.3f)

    private fun checkListLabel(label: String, fontScale: Float) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                ConversationContent(state.value, {}, {}, {}, {}, {},
                    templates = listOf(MessageTemplate("1", "Trip", "On my way")))
            }
        }
        compose.onNodeWithTag("composer_input").requestFocus()
        val row = templates.getUnclippedBoundsInRoot()
        val first = chip(label).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(first.left >= row.left && first.right <= row.right)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(label, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val text = layouts.single()
        assertEquals(fontScale, text.layoutInput.density.fontScale, 0.01f)
        assertEquals(1, text.lineCount)
        assertFalse("$label was clipped in $first, row $row", text.isLineEllipsized(0))
    }

    @Test
    fun templateKeyboardTraversalActivatesChipsAndReturnsToTheSelection() {
        lateinit var mode: InputModeManager
        compose.setContent {
            mode = LocalInputModeManager.current
            ConversationContent(state.value, {}, {}, {}, {}, {}, initialComposerText = "abcd",
                templates = listOf(MessageTemplate("1", "Trip", "XYZ"), MessageTemplate("2", "Later", "Call")))
        }
        compose.runOnIdle { assertTrue(mode.requestInputMode(InputMode.Keyboard)) }
        val field = compose.onNodeWithTag("composer_input")
        val first = chip("Message templates")
        field.requestFocus().selectRange(TextRange(3, 1))
        fun enterRow() {
            field.assertIsFocused().performKeyInput { pressKey(Key.Tab) }
            first.assertIsFocused()
            templates.assertIsDisplayed()
        }
        enterRow()
        first.performKeyInput { pressKey(Key.Tab) }
        chip("Trip").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        field.assertIsFocused().assertTextEquals("abc XYZd")
        assertEquals(TextRange(7), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        enterRow()
        first.performKeyInput { pressKey(Key.DirectionRight) }
        chip("Trip").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        chip("Later").assertIsFocused().performKeyInput { pressKey(Key.Spacebar) }
        field.assertIsFocused().assertTextEquals("abc XYZ Calld")
        enterRow()
        first.performKeyInput { pressKey(Key.Enter) }
        card("Trip").assertIsDisplayed().performClick()
        field.assertIsFocused().assertTextEquals("abc XYZ Call XYZd")
        enterRow()
        first.performKeyInput { pressKey(Key.Spacebar) }
        card("Trip").assertIsDisplayed()
        dismissCards()
        field.assertIsFocused().assertTextEquals("abc XYZ Call XYZd")
    }

    @Test @Config(qualifiers = "w320dp-h568dp")
    fun templateKeyboardFindsTheFirstChipAfterScrollingAndCanLeaveTheRow() {
        lateinit var mode: InputModeManager
        lateinit var focus: FocusManager
        val rows = List(50) { MessageTemplate("id-$it", "Trip $it", "body $it") }
        compose.setContent {
            mode = LocalInputModeManager.current
            focus = LocalFocusManager.current
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                ConversationContent(state.value, {}, {}, {}, {}, {}, templates = rows)
            }
        }
        compose.runOnIdle { assertTrue(mode.requestInputMode(InputMode.Keyboard)) }
        val field = compose.onNodeWithTag("composer_input")
        field.requestFocus()
        templates.performScrollToIndex(50)
        chip("Message templates").assertDoesNotExist()
        field.performKeyInput { pressKey(Key.Tab) }
        chip("Message templates").assertIsFocused().assertIsDisplayed().performKeyInput { pressKey(Key.Tab) }
        chip("Trip 0").assertIsFocused().assertIsDisplayed().performKeyInput { pressKey(Key.Spacebar) }
        field.assertIsFocused().assertTextEquals("body 0")
        field.performKeyInput { pressKey(Key.Tab) }
        chip("Message templates").assertIsFocused()
        compose.runOnIdle { focus.clearFocus() }
        templates.assertDoesNotExist()
    }
}
