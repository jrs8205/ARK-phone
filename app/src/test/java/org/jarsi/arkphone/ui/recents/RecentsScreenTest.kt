package org.jarsi.arkphone.ui.recents

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.jarsi.arkphone.data.ArkPhoneDatabase
import org.jarsi.arkphone.data.RoomWhatsAppCallLogRepository
import org.jarsi.arkphone.data.TableWriteLock
import org.jarsi.arkphone.data.WhatsAppCallEntity
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.data.model.CallType
import org.jarsi.arkphone.data.model.SimAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class RecentsScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun entry(
        source: CallSource = CallSource.PHONE,
        number: String = "0401234567",
        name: String? = "Matti Meikäläinen",
        simAccountId: String? = null,
    ) = CallLogEntry(
        id = 1,
        number = number,
        displayName = name,
        type = CallType.INCOMING,
        timestampMillis = 0,
        durationSeconds = 10,
        source = source,
        simAccountId = simAccountId,
    )

    private fun setContent(
        entry: CallLogEntry,
        count: Int = 1,
        simAccounts: List<SimAccount> = emptyList(),
        onOpenDetails: (String) -> Unit = {},
        onOpenNameDetails: (String) -> Unit = {},
        onWhatsAppCall: (CallLogEntry) -> Unit = {},
    ) {
        composeRule.setContent {
            RecentsContent(
                uiState = RecentsUiState(
                    loading = false,
                    entries = listOf(GroupedCallLogEntry(entry, count)),
                    simAccounts = simAccounts,
                ),
                onCall = {},
                onRequestPermissions = {},
                onOpenDetails = onOpenDetails,
                onOpenNameDetails = onOpenNameDetails,
                onWhatsAppCall = onWhatsAppCall,
            )
        }
    }

    private val twoSims = listOf(
        SimAccount("sub-1", "DNA", null),
        SimAccount("sub-2", "Elisa", null),
    )

    @Test
    fun theSimNameIsShownOnARowWhenTheDeviceHasSeveralSims() {
        setContent(entry(simAccountId = "sub-2"), simAccounts = twoSims)
        composeRule.onNodeWithText("Elisa", substring = true).assertIsDisplayed()
    }

    @Test
    fun theSimNameIsHiddenOnASingleSimDevice() {
        setContent(
            entry(simAccountId = "sub-1"),
            simAccounts = listOf(SimAccount("sub-1", "DNA", null)),
        )
        composeRule.onNodeWithText("DNA", substring = true).assertDoesNotExist()
    }

    @Test
    fun anOldWhatsAppNameOpensNumberDetailsAndKeepsCarrierCallsSeparate() {
        val number = "+358 40 1960771"
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), ArkPhoneDatabase::class.java,
        ).allowMainThreadQueries().build()
        val old = try {
            runBlocking {
                val dao = db.whatsAppCallDao()
                dao.insert(WhatsAppCallEntity(
                    callerName = "\u2066$number\u2069", callerNumber = null, type = "MISSED",
                    timestampMillis = 1000, durationSeconds = 0, isVideo = false,
                ))
                RoomWhatsAppCallLogRepository(dao, TableWriteLock {}).calls().first().single()
            }
        } finally {
            db.close()
        }
        val newer = entry(CallSource.WHATSAPP, number, name = null)
        val carrier = entry(CallSource.PHONE, number, name = null)
        val grouped = groupConsecutiveCalls(listOf(newer, old, carrier))
        assertEquals(listOf(2, 1), grouped.map { it.count })
        assertEquals(true, matchesCallQuery(old, "0401960771"))
        var opened: String? = null
        setContent(old, onOpenDetails = { opened = it }, onOpenNameDetails = { error("Opened a name") })
        composeRule.onNodeWithText(number).performClick()
        assertEquals(number, opened)
        composeRule.onNodeWithContentDescription("Call on WhatsApp").assertIsDisplayed()
    }

    @Test
    fun aNumberlessWhatsAppRowOpensNameDetails() {
        val openedNames = mutableListOf<String>()
        val openedNumbers = mutableListOf<String>()
        setContent(
            entry(source = CallSource.WHATSAPP, number = ""),
            onOpenDetails = { openedNumbers += it },
            onOpenNameDetails = { openedNames += it },
        )
        composeRule.onNodeWithText("Matti Meikäläinen").performClick()
        assertEquals(listOf("Matti Meikäläinen"), openedNames)
        assertEquals(emptyList<String>(), openedNumbers)
    }

    @Test
    fun longPressOnARowCopiesTheNumber() {
        setContent(entry())
        composeRule.onNodeWithText("Matti Meikäläinen").performTouchInput { longClick() }
        val clipboard = ApplicationProvider.getApplicationContext<android.app.Application>()
            .getSystemService(android.content.ClipboardManager::class.java)
        assertEquals("0401234567", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun groupedRowShowsTheCallCount() {
        setContent(entry(), count = 3)
        composeRule.onNodeWithText("Matti Meikäläinen (3)").assertExists()
    }

    @Test
    fun whatsAppRowCallsBackThroughTheWhatsAppButton() {
        var called: CallLogEntry? = null
        val entry = entry(source = CallSource.WHATSAPP)
        setContent(entry, onWhatsAppCall = { called = it })
        composeRule.onNodeWithContentDescription("Call on WhatsApp").performClick()
        assertEquals(entry, called)
    }

    @Test
    fun phoneRowKeepsThePlainCallButton() {
        setContent(entry(source = CallSource.PHONE))
        composeRule.onNodeWithContentDescription("Call").performClick()
        composeRule.onAllNodesWithContentDescription("Call on WhatsApp").assertCountEquals(0)
    }

    @Test
    fun aRowWithoutANumberDoesNotOpenDetails() {
        var opened: String? = null
        setContent(
            entry(source = CallSource.WHATSAPP, number = ""),
            onOpenDetails = { opened = it },
        )
        composeRule.onNodeWithText("Matti Meikäläinen").performClick()
        assertNull(opened)
    }
}
