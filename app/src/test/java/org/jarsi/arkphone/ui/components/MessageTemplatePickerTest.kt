package org.jarsi.arkphone.ui.components

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jarsi.arkphone.data.MessageTemplate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w320dp-h800dp", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MessageTemplatePickerTest {
    @get:Rule val compose = createComposeRule()

    @Test fun longPreviewAndTitleEllipsizeButTheWholeCardReturnsTheOriginal() {
        // The bottom sheet has its own window. Check its actual text density below.
        RuntimeEnvironment.setFontScale(2f)
        val title = "W".repeat(40)
        val text = "  Long message 🙂\n" + "More text & + ".repeat(30) + "  "
        val choices = mutableListOf<String?>()
        compose.setContent {
            MessageTemplatePicker(listOf(MessageTemplate("1", title, text)), {}, firstLabel = "Blank") {
                choices.add(it)
            }
        }
        val blank = compose.onNodeWithText("Blank").assertHeightIsAtLeast(48.dp).assertHasClickAction()
        val card = compose.onNodeWithText(title).assertTextContains(text).assertHasClickAction()
            .assertHeightIsAtLeast(48.dp)
        assertTrue(blank.fetchSemanticsNode().boundsInRoot.bottom < card.fetchSemanticsNode().boundsInRoot.top)
        fun checkLines(label: String, count: Int) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(2f, layouts.single().layoutInput.density.fontScale, 0.01f)
            assertEquals(count, layouts.single().lineCount)
            assertTrue(layouts.single().isLineEllipsized(count - 1))
        }
        checkLines(title, 2)
        checkLines(text, 3)
        blank.performClick()
        card.performClick()
        compose.runOnIdle { assertEquals(listOf(null, text), choices) }
    }

    @Test fun singleLineChoicesAndNamelessTemplatesDoNotRepeatTheTitle() {
        val text = "\r\nFirst line\r\nSecond line\r\nThird line"
        val choices = mutableListOf<String?>()
        compose.setContent {
            MessageTemplatePicker(listOf(
                MessageTemplate("1", "Empty", ""),
                MessageTemplate("2", "Same", "Same"),
                MessageTemplate("3", "", text),
                MessageTemplate("4", "", "One line"),
            ), {}) { choices.add(it) }
        }
        for (label in listOf("Empty", "Same", "One line")) {
            compose.onNodeWithText(label).assertTextEquals(label).assertHeightIsAtLeast(48.dp)
        }
        compose.onNodeWithText("First line").assertTextEquals("First line", "Second line\nThird line").performClick()
        compose.runOnIdle { assertEquals(listOf(text), choices) }
    }

    @Test fun disabledChoicesStayDisabledIncludingThePreviewAndFirstChoice() {
        compose.setContent {
            MessageTemplatePicker(listOf(MessageTemplate("1", "Name", "Body")), {},
                firstLabel = "Blank", enabled = false) { fail("Unexpected selection") }
        }
        compose.onNodeWithText("Blank").assertIsNotEnabled()
        compose.onNodeWithText("Body").assertIsNotEnabled().assertTextContains("Name")
    }
}
