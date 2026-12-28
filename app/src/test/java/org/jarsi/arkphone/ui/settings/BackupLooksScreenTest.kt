package org.jarsi.arkphone.ui.settings

import android.app.Application
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jarsi.arkphone.looks.LookCounts
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupLooksScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun confirmationShowsBothCountsAtLargeScale() {
        RuntimeEnvironment.setFontScale(2f)
        val pending = PendingRestore(Uri.EMPTY, false, RestorePreview(null, "", 3, LookCounts(12, 7)))
        compose.setContent { BackupContent(BackupUiState(pendingRestore = pending), {}) }
        compose.onNodeWithText("phone number: 12. Left out: 7.", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Restore") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    @Test fun exportNamesOmittedPictures() {
        compose.setContent { BackupContent(BackupUiState(message = BackupMessage.SavedWithoutPictures(5)), {}) }
        compose.onNodeWithText("Call screen pictures left out: 5.", substring = true).assertIsDisplayed()
    }
}
