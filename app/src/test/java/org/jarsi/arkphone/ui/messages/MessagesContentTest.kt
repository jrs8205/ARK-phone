package org.jarsi.arkphone.ui.messages

import android.app.Application
import android.text.format.DateFormat
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Date
import org.jarsi.arkphone.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class MessagesContentTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun item(
        threadId: Long = 3,
        title: String = "Matti",
        snippet: String? = "Nähdään huomenna",
        unread: Boolean = false,
    ) = ConversationItem(
        conversation = Conversation(
            threadId = threadId,
            addresses = listOf("+358441234567"),
            snippet = snippet,
            timestampMillis = 0,
            unread = unread,
        ),
        title = title,
        photoUri = null,
        isGroup = false,
    )

    @Test
    fun rowShowsTitleAndSnippetAndOpensThread() {
        var openedThread: Long? = null
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item()),
                    hasReadSmsPermission = true,
                ),
                onQueryChange = {},
                onOpenThread = { openedThread = it },
                onNewMessage = {},
                onRequestPermission = {},
            )
        }
        composeRule.onNodeWithText("Matti").assertIsDisplayed()
        composeRule.onNodeWithText("Nähdään huomenna").assertIsDisplayed()
        composeRule.onNodeWithText("Matti").performClick()
        assertEquals(3L, openedThread)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w400dp-h1000dp")
    fun aConversationBumpedToTheTopIsRevealed() {
        val many = (1L..30L).map { id ->
            item(threadId = id, title = "Ketju $id", snippet = null)
        }
        var uiState by mutableStateOf(
            MessagesUiState(
                loading = false,
                conversations = many,
                hasReadSmsPermission = true,
            ),
        )
        composeRule.setContent {
            MessagesContent(
                uiState = uiState,
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
            )
        }
        composeRule.onNodeWithText("Ketju 1").assertIsDisplayed()

        // The last conversation gets a new message and jumps to the top.
        uiState = uiState.copy(
            conversations = listOf(many.last()) + many.dropLast(1),
        )

        composeRule.onNodeWithText("Ketju 30").assertIsDisplayed()
    }

    @Test
    fun unreadRowShowsTheDot() {
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item(unread = true)),
                    hasReadSmsPermission = true,
                ),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
            )
        }
        composeRule.onNodeWithTag("unread", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun longPressTogglesTheRowIntoSelection() {
        var toggled: Long? = null
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item()),
                    hasReadSmsPermission = true,
                ),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
                onToggleSelection = { toggled = it },
            )
        }
        composeRule.onNodeWithText("Matti").performTouchInput { longClick() }
        assertEquals(3L, toggled)
    }

    @Test
    fun selectionModeTapTogglesInsteadOfOpening() {
        var toggled: Long? = null
        var opened: Long? = null
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item()),
                    hasReadSmsPermission = true,
                    selectedThreadIds = setOf(3L),
                ),
                onQueryChange = {},
                onOpenThread = { opened = it },
                onNewMessage = {},
                onRequestPermission = {},
                onToggleSelection = { toggled = it },
            )
        }
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
        composeRule.onNodeWithText("Matti").performClick()
        assertEquals(3L, toggled)
        assertEquals(null, opened)
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp", application = Application::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowThreadSelectionKeepsItsFullTitleAndOriginalActions() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MessagesContent(
                    uiState = MessagesUiState(
                        loading = false,
                        conversations = listOf(item(), item(4)),
                        hasReadSmsPermission = true,
                        selectedThreadIds = setOf(3L),
                    ),
                    onQueryChange = {},
                    onOpenThread = {},
                    onNewMessage = {},
                    onRequestPermission = {},
                )
            }
        }
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Select all").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Delete").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Copy").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Share").assertDoesNotExist()
    }

    @Test
    fun selectionModeHidesTheNewMessageButton() {
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item()),
                    hasReadSmsPermission = true,
                    selectedThreadIds = setOf(3L),
                ),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
            )
        }
        composeRule.onNodeWithContentDescription("New message").assertDoesNotExist()
    }

    @Test
    fun selectAllActionSelectsEverything() {
        var selectedAll = false
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item(), item(threadId = 4, title = "Liisa")),
                    hasReadSmsPermission = true,
                    selectedThreadIds = setOf(3L),
                ),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
                onSelectAll = { selectedAll = true },
            )
        }
        composeRule.onNodeWithContentDescription("Select all").performClick()
        assertEquals(true, selectedAll)
    }

    @Test
    fun selectAllActionOffersDeselectingWhenEverythingIsSelected() {
        var selectedAll = false
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item(), item(threadId = 4, title = "Liisa")),
                    hasReadSmsPermission = true,
                    selectedThreadIds = setOf(3L, 4L),
                ),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
                onSelectAll = { selectedAll = true },
            )
        }
        composeRule.onNodeWithContentDescription("Deselect all").performClick()
        assertEquals(true, selectedAll)
    }

    @Test
    fun deleteActionConfirmsWithTheCountAndDeletes() {
        var deleted = false
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item(), item(threadId = 4, title = "Liisa")),
                    hasReadSmsPermission = true,
                    selectedThreadIds = setOf(3L, 4L),
                ),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
                onDeleteSelected = { deleted = true },
            )
        }
        composeRule.onNodeWithContentDescription("Delete").performClick()
        composeRule.onNodeWithText("Delete 2 conversations?").assertIsDisplayed()
        composeRule.onNodeWithText("Delete").performClick()
        assertEquals(true, deleted)
    }

    @Test
    fun settingsGearOpensSettings() {
        var opened = false
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(
                    loading = false,
                    conversations = listOf(item()),
                    hasReadSmsPermission = true,
                ),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
                onOpenSettings = { opened = true },
            )
        }
        composeRule.onNodeWithContentDescription("Settings").performClick()
        assertEquals(true, opened)
    }

    @Test
    fun missingPermissionShowsTheRequestButton() {
        var requested = false
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(loading = false, hasReadSmsPermission = false),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = { requested = true },
            )
        }
        composeRule.onNodeWithText("To show your messages, allow SMS access.")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("grant_sms").performClick()
        assertEquals(true, requested)
    }

    @Test
    fun todaysRowShowsTheSystemClockTime() {
        val now = Date()
        val row = item()
        val today = row.copy(conversation = row.conversation.copy(timestampMillis = now.time))
        composeRule.setContent {
            MessagesContent(
                uiState = MessagesUiState(loading = false, conversations = listOf(today)),
                onQueryChange = {},
                onOpenThread = {},
                onNewMessage = {},
                onRequestPermission = {},
            )
        }
        val format = DateFormat.getTimeFormat(ApplicationProvider.getApplicationContext())
        composeRule.onNodeWithText(format.format(now)).assertIsDisplayed()
    }

    @Test
    fun draftOnlyOpensByRecipientsAndShowsClockAndDeleteWarning() {
        var opened = emptyList<String>()
        val draft = item(-1, snippet = ".").copy(hasDraft = true, hasSchedules = true)
        var ui by mutableStateOf(MessagesUiState(loading = false, conversations = listOf(draft)))
        composeRule.setContent {
            MessagesContent(ui, {}, { error("local id sent to provider") }, {}, {},
                onOpenLocal = { opened = it })
        }
        composeRule.onNodeWithText("Draft .").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Scheduled messages").assertExists()
        composeRule.onNodeWithText("Matti").performClick()
        assertEquals(draft.conversation.addresses, opened)
        composeRule.runOnIdle { ui = ui.copy(selectedThreadIds = setOf(-1L)) }
        composeRule.onNodeWithContentDescription("Delete").performClick()
        composeRule.onNodeWithText("Scheduled messages will also be canceled.", substring = true).assertExists()
    }
}
