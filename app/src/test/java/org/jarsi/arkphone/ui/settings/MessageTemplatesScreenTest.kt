package org.jarsi.arkphone.ui.settings

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.MessageTemplateRepository
import org.jarsi.arkphone.testing.InMemoryPreferencesDataStore
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MessageTemplatesScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test @Config(qualifiers = "w320dp-h800dp", application = Application::class)
    fun tappingThePreviewEditsTheFullTextAtDoubleScale() = runTest {
        val repo = MessageTemplateRepository(InMemoryPreferencesDataStore())
        val body = "Leaving now\n" + "Long message ".repeat(20)
        check(repo.save(null, "Trip", body))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MessageTemplatesScreen(repo) {}
            }
        }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Trip").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(body).assertTextContains("Trip").assertHasClickAction()
            .assertHeightIsAtLeast(48.dp).assertIsDisplayed().performClick()
        compose.onNodeWithTag("template_text").assertTextContains(body)
    }

    @Test fun createEditAndDeleteRequireValidInputAndConfirmation() {
        val repo = MessageTemplateRepository(InMemoryPreferencesDataStore())
        compose.setContent { MessageTemplatesScreen(repo) {} }
        fun await(label: String) = compose.waitUntil(5000) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
        await("Add template")
        compose.onNodeWithText("Add template").performClick()
        val save = compose.onNodeWithText("Save")
        save.assertIsNotEnabled()
        val body = compose.onNodeWithTag("template_text")
        body.performTextReplacement("🙂".repeat(1001))
        save.assertIsNotEnabled()
        body.performTextReplacement("First\nnext")
        save.performClick()
        await("First")
        compose.onNodeWithText("First").performClick()
        compose.onNodeWithTag("template_name").performTextReplacement("Trip")
        save.performClick()
        await("Trip")
        compose.onNodeWithText("Trip").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete template?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        body.assertTextContains("First\nnext")
        compose.onNodeWithText("Delete").performClick()
        compose.onNode(hasText("Delete") and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Trip").fetchSemanticsNodes().isEmpty() }
    }
}
