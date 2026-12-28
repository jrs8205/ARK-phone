package org.jarsi.arkphone.ui.contactcard

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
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
    private val repo by lazy {
        CallLookRepository(dir, data, { 10L }, Dispatchers.IO) {
            LookBook(listOf(LookContact(1, "key", listOf(11), listOf("0401234567"), "Helper")), "FI")
        }
    }
    private val editor by lazy { LookEditorViewModel(repo, Dispatchers.IO) }
    private val details = ContactDetails(1, "Helper", null, false, listOf(LabeledField("0401234567", null)))
    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().assertIsDisplayed().performClick()
    private fun idle() = compose.waitUntil(5000) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        !editor.state.value.busy
    }

    private fun saveVisible(scale: Float) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                LookEditor(details, "0401234567", editor) {}
            }
        }
        idle()
        val source = tmp.newFile()
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        compose.runOnIdle {
            editor.pick(ApplicationProvider.getApplicationContext<Application>().contentResolver, Uri.fromFile(source))
        }
        idle()
        assertNotNull(editor.state.value.look.bitmap)
        val save = compose.onNodeWithText("Save")
        val initial = save.assertIsDisplayed().getUnclippedBoundsInRoot()
        save.assert(!hasAnyAncestor(hasScrollAction()))
        tap("Lavender")
        assertEquals(initial, save.assertIsDisplayed().getUnclippedBoundsInRoot())
        compose.onNodeWithText("ARK call").performScrollTo()
        assertEquals(initial, save.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test @Config(qualifiers = "w411dp-h914dp")
    fun saveAlwaysVisibleAtNormalSize() = saveVisible(1f)

    @Test fun saveAlwaysVisibleAtDoubleScale() = saveVisible(2f)

    @Test fun backWithChangesAllowsCancellingOrConfirmingDiscard() {
        var exits = 0
        lateinit var dispatcher: androidx.activity.OnBackPressedDispatcher
        compose.setContent {
            dispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            LookEditor(details, null, editor) { exits++ }
        }
        idle()
        tap("Sea")
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(0, exits) }
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertEquals("meri", editor.state.value.look.color)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNode(hasText("Leave without saving") and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle { assertEquals(1, exits) }
        assertNull(runBlocking { repo.forContact(1) })
    }

    @Test fun pictureAndColourAreDraftsDefaultRemovesBothAndErrorsNeverExposeRepositoryText() {
        compose.setContent { }
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val source = tmp.newFile()
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        fun start() {
            compose.runOnIdle { editor.open(1) }
            idle()
        }
        fun pick(file: File) {
            compose.runOnIdle { editor.pick(ctx.contentResolver, Uri.fromFile(file)) }
            idle()
        }
        fun save() {
            compose.runOnIdle { editor.save() }
            idle()
        }
        start()
        pick(tmp.newFile().apply { writeText("not an image") })
        assertEquals(R.string.look_invalid_picture, editor.state.value.error)
        pick(source)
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
        var exits = 0
        compose.setContent { LookEditor(details, null, editor) { exits++ } }
        idle()
        compose.onNodeWithText("ARK call").assertDoesNotExist()
        tap("Lavender")
        compose.onNodeWithText("Save").assertIsDisplayed().performClick()
        compose.waitUntil(5000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            exits == 1
        }
        val look = runBlocking { repo.forContact(1)!! }
        assertEquals("laventeli", look.color)
        assertNull(look.picture)
    }

    @Test fun largeFontBothThemesCarrierAndArkPreviewsAndExplicitExit() {
        val dark = mutableStateOf(false)
        var exits = 0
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
        tap("Leave without saving")
        compose.runOnIdle { assertEquals(1, exits) }
        assertNull(runBlocking { repo.forContact(1) })
    }
}
