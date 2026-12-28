package org.jarsi.arkphone.ui.contactcard

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.view.View
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.ContactDetails
import org.jarsi.arkphone.data.model.LabeledField
import org.jarsi.arkphone.looks.*
import org.jarsi.arkphone.testing.InMemoryPreferencesDataStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w320dp-h568dp", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LookEditorTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private val data = InMemoryPreferencesDataStore()
    private val dir get() = File(tmp.root, "looks")
    private fun repository() = CallLookRepository(dir, data, { 10L }, Dispatchers.IO) {
        LookBook(listOf(LookContact(1, "key", listOf(11), listOf("0401234567"), "Helper")), "FI")
    }
    private val repo by lazy { repository() }
    private val editor by lazy { LookEditorViewModel(repo, Dispatchers.IO) }
    private val details = ContactDetails(1, "Helper", null, false, listOf(LabeledField("0401234567", null)))
    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().assertIsDisplayed().performClick()
    private fun idle(model: LookEditorViewModel = editor) = compose.waitUntil(5000) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        !model.state.value.busy
    }

    private var exits = 0
    private lateinit var dispatcher: OnBackPressedDispatcher
    private lateinit var root: View
    private val arrow get() = compose.onNodeWithContentDescription("Back")
    private val thumbnail get() = compose.onNodeWithTag("look_thumbnail")
    private fun dialog(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun open(scale: Float = 2f) {
        // The confirmation dialog has its own window and density.
        RuntimeEnvironment.setFontScale(scale)
        compose.setContent {
            root = LocalView.current
            dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                LookEditor(details, "0401234567", editor) { exits++ }
            }
        }
        idle()
    }

    private fun back() = compose.runOnIdle { dispatcher.onBackPressed() }

    private fun source(): File {
        val source = tmp.newFile()
        val bitmap = Bitmap.createBitmap(96, 32, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        Canvas(bitmap).drawRect(32f, 0f, 64f, 32f, Paint().apply { color = Color.RED })
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return source
    }

    private fun pick(file: File = source(), model: LookEditorViewModel = editor) {
        compose.runOnIdle { model.pick(app.contentResolver, Uri.fromFile(file)) }
        idle(model)
    }

    private fun waitForExit() = compose.waitUntil(5000) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        exits == 1
    }

    private fun saveLast(scale: Float) {
        open(scale)
        val save = compose.onNodeWithText("Save")
        save.assert(hasAnyAncestor(hasScrollAction())).performScrollTo().assertIsDisplayed()
        val list = compose.onNode(hasScrollAction())
        list.onChildren().onLast().assert(hasText("Save"))
        val bounds = save.getUnclippedBoundsInRoot()
        val lastPreview = compose.onNodeWithText("ARK call").getUnclippedBoundsInRoot()
        assertTrue(bounds.top >= lastPreview.bottom)
        assertEquals(lastPreview.right - lastPreview.left, bounds.right - bounds.left)
        compose.onNodeWithText("Leave without saving").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "w411dp-h914dp")
    fun saveEndsTheListAtNormalSize() = saveLast(1f)

    @Test fun saveEndsTheListAtDoubleScale() = saveLast(2f)

    @Test fun noSeparateLeaveButton() {
        open()
        compose.onNodeWithText("Leave without saving").assertDoesNotExist()
    }

    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private fun checkThumbnail() {
        val choose = compose.onNodeWithText(app.getString(R.string.look_pick)).assertIsEnabled()
        val remove = compose.onNodeWithText(app.getString(R.string.look_remove)).assertIsEnabled()
        val image = thumbnail.assertIsDisplayed().getUnclippedBoundsInRoot()
        val button = choose.assertIsDisplayed().getUnclippedBoundsInRoot()
        val below = remove.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(72f, (image.bottom - image.top).value, 0.5f)
        assertTrue(image.right <= button.left || image.left >= button.right)
        assertTrue(image.top < button.bottom && image.bottom > button.top)
        val list = compose.onNode(hasScrollAction()).getUnclippedBoundsInRoot()
        for (box in listOf(image, button, below)) {
            assertTrue("clipped: $box in $list", box.left >= list.left && box.top >= list.top &&
                box.right <= list.right && box.bottom <= list.bottom)
        }
        // Only the red middle third of the 3:1 source should fill the rounded square.
        val bounds = thumbnail.fetchSemanticsNode().boundsInRoot
        val w = bounds.width.toInt()
        val h = bounds.height.toInt()
        val pixels = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        compose.runOnIdle { root.draw(Canvas(pixels).apply { translate(-bounds.left, -bounds.top) }) }
        fun red(x: Int, y: Int) = pixels.getPixel(x, y).let { Color.red(it) > 200 && Color.blue(it) < 50 }
        assertTrue(red(w / 5, h / 5) && red(w * 4 / 5, h * 4 / 5))
        assertFalse(red(0, 0))
    }

    @Test fun pickedPictureAppearsBesidePickerAndRemoveDropsOnlyThePicture() {
        open()
        thumbnail.assertDoesNotExist()
        tap("Sea")
        pick()
        checkThumbnail()
        assertNull(runBlocking { repo.forContact(1) })
        tap("Remove picture")
        thumbnail.assertDoesNotExist()
        compose.onNodeWithText("Remove picture").assertDoesNotExist()
        assertEquals("meri", editor.state.value.look.color)
    }

    @Test fun savedPictureAppearsBesidePickerAndDefaultClearsIt() {
        assertTrue(runBlocking { repo.save(1, "meri", LookPicture.fromFile(source())!!) })
        open()
        checkThumbnail()
        tap("Default")
        thumbnail.assertDoesNotExist()
        compose.onNodeWithText("Remove picture").assertDoesNotExist()
        assertNull(editor.state.value.look.color)
        back()
        dialog("Discard changes").performClick()
        waitForExit()
        assertNotNull(runBlocking { repo.forContact(1)!!.picture })
    }

    private fun checkQuestion(question: String = "Save changes?") {
        dialog(question).assertIsDisplayed()
        val layout = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(question, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertEquals(2f, layout.single().layoutInput.density.fontScale, 0.01f)
        val area = compose.onNode(isDialog()).getUnclippedBoundsInRoot()
        for (id in listOf(R.string.look_save, R.string.look_discard_changes, R.string.common_cancel)) {
            val label = app.getString(id)
            val button = dialog(label).assertIsEnabled().assertIsDisplayed().assertHasClickAction()
            val box = button.getUnclippedBoundsInRoot()
            assertTrue("$label clipped: $box in $area", box.left >= area.left && box.top >= area.top &&
                box.right <= area.right && box.bottom <= area.bottom)
        }
        assertEquals(0, exits)
    }

    @Test @Config(qualifiers = "fr-w320dp-h568dp")
    fun longPictureAndDialogLabelsFitAtDoubleScale() {
        open()
        pick()
        checkThumbnail()
        back()
        val question = app.getString(R.string.look_save_question)
        assertNotEquals("Save changes?", question)
        checkQuestion(question)
        dialog(app.getString(R.string.common_cancel)).performClick()
        checkThumbnail()
    }

    @Test fun backWithColourChangeAllowsCancelAndArrowDiscardsWithoutChangingStorage() {
        assertTrue(runBlocking { repo.save(1, "meri", null) })
        open()
        tap("Lavender")
        back()
        checkQuestion()
        dialog("Cancel").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Lavender").assertIsSelected()
        arrow.performClick()
        checkQuestion()
        dialog("Discard changes").performClick()
        waitForExit()
        assertEquals("meri", runBlocking { repo.forContact(1)!!.color })
    }

    @Test fun arrowAfterPickAllowsCancelAndSystemBackSavesPictureAndExits() {
        open()
        pick()
        arrow.performClick()
        checkQuestion()
        dialog("Cancel").performClick()
        checkThumbnail()
        assertNull(runBlocking { repo.forContact(1) })
        back()
        checkQuestion()
        dialog("Save").performClick()
        waitForExit()
        assertNotNull(runBlocking { repo.forContact(1)!!.picture })
    }

    @Test fun failedDialogSaveKeepsDraftAndErrorAndCanRetry() {
        open()
        tap("Sea")
        back()
        data.beforeNextUpdate = { throw IOException("private path") }
        dialog("Save").performClick()
        idle()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Could not load or save the call screen. Try again.").assertIsDisplayed()
        assertNull(runBlocking { repo.forContact(1) })
        assertEquals(0, exits)
        compose.onNodeWithText("Sea").assertIsSelected()
        back()
        dialog("Save").performClick()
        waitForExit()
        assertEquals("meri", runBlocking { repo.forContact(1)!!.color })
    }

    @Test fun unchangedBackExitsWithoutAsking() {
        open()
        back()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(1, exits)
    }

    @Test fun backIsIgnoredWhileSaving() {
        open()
        tap("Sea")
        val resume = CompletableDeferred<Unit>()
        data.beforeNextUpdate = { resume.await() }
        try {
            tap("Save")
            arrow.assertIsNotEnabled()
            back()
            compose.onNode(isDialog()).assertDoesNotExist()
            assertEquals(0, exits)
        } finally {
            resume.complete(Unit)
        }
        waitForExit()
    }

    @Test fun freshEditorAfterStateRestorationDropsUnsavedColourPictureAndQuestion() {
        assertTrue(runBlocking { repo.save(1, "meri", null) })
        val restore = StateRestorationTester(compose)
        lateinit var active: LookEditorViewModel
        restore.setContent {
            active = remember { LookEditorViewModel(repository(), Dispatchers.IO) }
            LookEditor(details, null, active) {}
        }
        idle(active)
        val original = active
        tap("Lavender")
        pick(model = active)
        assertNotNull(active.state.value.look.bitmap)
        assertEquals("laventeli", active.state.value.look.color)
        arrow.performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        assertNotSame(original, active)
        idle(active)
        compose.onNode(isDialog()).assertDoesNotExist()
        assertFalse(active.hasChanges())
        assertEquals("meri", active.state.value.look.color)
        assertNull(active.state.value.look.bitmap)
        assertTrue(dir.listFiles()!!.none { it.extension == "jpg" })
    }

    @Test fun pictureAndColourAreDraftsDefaultRemovesBothAndErrorsNeverExposeRepositoryText() {
        compose.setContent { }
        fun start() {
            compose.runOnIdle { editor.open(1) }
            idle()
        }
        fun save() {
            compose.runOnIdle { editor.save() }
            idle()
        }
        start()
        pick(tmp.newFile().apply { writeText("not an image") })
        assertEquals(R.string.look_invalid_picture, editor.state.value.error)
        pick()
        assertNotNull(editor.state.value.look.bitmap)
        assertNull(editor.state.value.look.color)
        compose.runOnIdle { editor.colour("meri") }
        save()
        val copy = dir.listFiles()!!.single { it.extension == "jpg" }
        assertEquals("meri", runBlocking { repo.forContact(1)!!.color })
        compose.runOnIdle { editor.close() }
        start()
        compose.runOnIdle { editor.removePicture() }
        assertNull(editor.state.value.look.bitmap)
        assertEquals("meri", editor.state.value.look.color)
        compose.runOnIdle { editor.close() }
        start()
        assertNotNull(editor.state.value.look.bitmap)
        compose.runOnIdle { editor.defaultLook() }
        data.beforeNextUpdate = { throw IOException("private path") }
        save()
        assertEquals(R.string.look_error, editor.state.value.error)
        assertTrue(copy.exists())
        save()
        assertFalse(copy.exists())
        assertNull(runBlocking { repo.forContact(1) })
    }

    @Test fun saveButtonPersistsAColourAloneAndClosesAnUnlinkedEditor() {
        compose.setContent { LookEditor(details, null, editor) { exits++ } }
        idle()
        compose.onNodeWithText("ARK call").assertDoesNotExist()
        tap("Lavender")
        tap("Save")
        waitForExit()
        val look = runBlocking { repo.forContact(1)!! }
        assertEquals("laventeli", look.color)
        assertNull(look.picture)
    }

    @Test fun largeFontBothThemesCarrierAndArkPreviewsAndExplicitExit() {
        val dark = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme(colorScheme = if (dark.value) darkColorScheme() else lightColorScheme()) {
                    LookEditor(details, "0401234567", editor) { exits++ }
                }
            }
        }
        idle()
        for (night in listOf(false, true)) {
            dark.value = night
            tap("Sea")
            assertEquals("meri", editor.state.value.look.color)
            for (mode in listOf("Incoming call", "Ongoing call", "ARK call")) {
                tap(mode)
                compose.onNodeWithText("Helper").assertExists()
                compose.onNodeWithText("0401234567").assertExists()
                compose.onNodeWithText(if (mode == "ARK call") "ARK call" else "SIM: 1").assertExists()
                compose.onNodeWithContentDescription(if (mode == "Ongoing call") "End call" else "Answer")
                    .assertIsDisplayed().assertHasNoClickAction()
                compose.onNodeWithContentDescription("Back").performClick()
            }
        }
        arrow.performClick()
        dialog("Discard changes").performClick()
        compose.runOnIdle { assertEquals(1, exits) }
        assertNull(runBlocking { repo.forContact(1) })
    }
}
