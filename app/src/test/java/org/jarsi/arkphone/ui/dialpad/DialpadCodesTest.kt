package org.jarsi.arkphone.ui.dialpad

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.telecom.DefaultDialerManager
import org.jarsi.arkphone.testing.FakeCallLogRepository
import org.jarsi.arkphone.testing.FakeContactsRepository
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.jarsi.arkphone.testing.FakeSmsRole
import org.jarsi.arkphone.testing.FakeSpeedDialRepository
import org.jarsi.arkphone.util.DialingRegion
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

internal class FakeDialpadTelephony : DialpadTelephony {
    val sent = mutableListOf<String>()
    var refuse = false
    var reads = 0
    var missingRole = false
    var slots: List<String?> = emptyList()

    override fun sendSpecialCode(digits: String) {
        sent += digits
        if (refuse) throw SecurityException()
    }

    override suspend fun readImeis(): ImeiResult {
        reads++
        if (refuse) throw SecurityException()
        return if (missingRole) ImeiResult.MissingSmsRole else ImeiResult.Slots(slots)
    }
}

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DialpadCodesTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)
    private val system = FakeDialpadTelephony()
    private val vm = DialpadViewModel(
        FakeContactsRepository(), FakeSpeedDialRepository(), FakeCallLogRepository(),
        DialingRegion { "FI" }, Dispatchers.Default, system,
    )
    private val calls = mutableListOf<String>()
    private val field get() = compose.onNode(hasSetTextAction())

    @After fun close() = vm.viewModelScope.cancel()

    private fun open(initial: String? = null) {
        compose.setContent { DialpadScreen(onCall = { calls += it }, viewModel = vm, initialNumber = initial) }
        field.assertIsFocused()
    }

    private fun paste(text: String) {
        compose.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("", text)) }
        field.performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()
    }

    @Test
    fun onlyWholeAsciiSpecialCodesMatch() {
        assertEquals(DialpadCode.Secret("001"), dialpadCode("*#*#001#*#*"))
        assertEquals(DialpadCode.Imei, dialpadCode("*#06#"))
        listOf("", "#222#", "*100#", "*#06", "*#06#1", " *#06#", "*#*##*#*", "*#*#x#*#*",
            "*#*#١#*#*", "*#*#1#*#", "0*#*#1#*#*", "*#*#1#*#*\n").forEach {
            assertNull(it, dialpadCode(it))
        }
    }

    @Test
    fun identifierAccessChangesAtAndroidTen() {
        for (role in listOf(false, true)) for (permission in listOf(false, true)) {
            assertEquals(permission, mayReadImei(28, role, permission))
            assertEquals(role, mayReadImei(29, role, permission))
            assertEquals(role, mayReadImei(36, role, permission))
        }
    }

    @Test
    fun platformChecksRolesOnEachUseAndReadsByModemSlot() = runTest {
        val permissions = FakePermissionChecker().apply { grant(Manifest.permission.READ_PHONE_STATE) }
        val sms = FakeSmsRole(false)
        val adapter = AndroidDialpadTelephony(
            app, DefaultDialerManager(app, permissions), sms, permissions, Dispatchers.Unconfined,
        )
        val radio = shadowOf(app.getSystemService(TelephonyManager::class.java))
        val telecom = shadowOf(app.getSystemService(TelecomManager::class.java))
        shadowOf(app.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY_CALLING, true)
        radio.setActiveModemCount(2)
        radio.setImei(0, "111111111111111")
        radio.setImei(1, "222222222222222")
        telecom.setDefaultDialerPackage(app.packageName)
        adapter.sendSpecialCode("001")
        assertEquals(ImeiResult.MissingSmsRole, adapter.readImeis())
        telecom.setDefaultDialerPackage("other")
        sms.held = true
        assertTrue(runCatching { adapter.sendSpecialCode("002") }.isFailure)
        assertEquals(listOf("001"), radio.sentDialerSpecialCodes)
        assertEquals(ImeiResult.Slots(listOf("111111111111111", "222222222222222")), adapter.readImeis())
        sms.held = false
        assertEquals(ImeiResult.MissingSmsRole, adapter.readImeis())
    }

    @Test
    fun keypadHandlesLastCharacterOnceAndLeavesServiceCallsAlone() {
        open()
        "*#*#4636#*#".forEach { compose.onNodeWithText(it.toString()).performClick() }
        compose.runOnIdle { assertTrue(system.sent.isEmpty()) }
        compose.onNodeWithText("*").performClick()
        compose.runOnIdle {
            assertEquals(listOf("4636"), system.sent)
            assertEquals("", vm.field.text.toString())
            assertTrue(calls.isEmpty())
        }
        for (number in listOf("#222#", "*100#", "+123456")) {
            paste(number)
            compose.onNodeWithContentDescription("Call").performClick()
            compose.runOnIdle { vm.onClear() }
        }
        assertEquals(listOf("#222#", "*100#", "+123456"), calls)
    }

    @Test
    fun externalFillsAndCursorChangesNeverExecuteAndCallIsBlocked() {
        open("*#*#4636#*#*")
        for (number in listOf("*#*#4636#*#*", "*#06#")) {
            compose.runOnIdle { vm.setNumber(number) }
            field.performTextInputSelection(TextRange(1))
            compose.onNodeWithContentDescription("Call").performClick()
            compose.runOnIdle {
                assertEquals(number, vm.field.text.toString())
                assertEquals(app.getString(org.jarsi.arkphone.R.string.dialpad_type_code), ShadowToast.getTextOfLatestToast())
                assertTrue(system.sent.isEmpty())
                assertTrue(calls.isEmpty())
                assertEquals(0, system.reads)
            }
        }
    }

    @Test
    fun pasteExecutesButARefusalKeepsTextAndDoesNotRetryOnSelection() {
        open()
        paste("*#*#001#*#*")
        assertEquals("", vm.field.text.toString())
        system.refuse = true
        paste("*#*#123#*#*")
        field.performTextInputSelection(TextRange(0))
        compose.onNodeWithContentDescription("Call").performClick()
        compose.runOnIdle {
            assertEquals(listOf("001", "123"), system.sent)
            assertEquals("*#*#123#*#*", vm.field.text.toString())
            assertTrue(calls.isEmpty())
        }
    }

    @Test
    fun hardwareKeysHandleBothKindsOfCodeAndCopyOnlyTheSelectedSlot() {
        system.slots = listOf("111111111111111", "222222222222222")
        open()
        val star = Key(KeyEvent.KEYCODE_STAR)
        field.performKeyInput {
            listOf(star, Key.Pound, star, Key.Pound, Key.Five, Key.Pound, star, Key.Pound, star)
                .forEach { pressKey(it) }
        }
        compose.runOnIdle { assertEquals(listOf("5"), system.sent) }
        field.performKeyInput {
            listOf(star, Key.Pound, Key.Zero, Key.Six, Key.Pound).forEach { pressKey(it) }
        }
        compose.onNodeWithText("111111111111111").assertExists()
        compose.onNodeWithText("222222222222222").assertExists()
        compose.onAllNodesWithText("Copy")[1].performClick()
        compose.runOnIdle {
            assertEquals("222222222222222", clipboard.primaryClip!!.getItemAt(0).text)
            assertTrue(clipboard.primaryClipDescription!!.extras.getBoolean("android.content.extra.IS_SENSITIVE"))
            assertEquals(1, system.reads)
            assertTrue(calls.isEmpty())
            assertEquals("", vm.field.text.toString())
        }
    }

    @Test
    fun missingMessagingRoleExplainsHowToSeeTheIdentifiers() {
        system.missingRole = true
        open()
        paste("*#06#")
        compose.onNodeWithText("default messaging app", substring = true).assertExists()
        compose.onNodeWithText("Device information").assertExists()
        compose.onNodeWithText("cannot read", substring = true).assertDoesNotExist()
    }

    @Test
    fun emptyPartialAndDeniedResultsOfferDeviceInfoAndNeverDial() {
        open()
        for (slots in listOf(emptyList(), listOf("111111111111111", null), listOf(""))) {
            system.slots = slots
            paste("*#06#")
            compose.onNodeWithText("Device information").assertExists()
            compose.onNodeWithText("cannot read all", substring = true).assertExists()
            if (slots.size == 2) compose.onNodeWithText("111111111111111").assertExists()
            compose.onNodeWithText("OK").performClick()
        }
        system.refuse = true
        paste("*#06#")
        compose.onNodeWithText("cannot read all", substring = true).assertExists()
        compose.onNodeWithText("Device information").performClick()
        compose.runOnIdle {
            assertEquals(Settings.ACTION_DEVICE_INFO_SETTINGS, shadowOf(app).nextStartedActivity.action)
            assertEquals("", vm.field.text.toString())
            assertEquals(4, system.reads)
            assertTrue(calls.isEmpty())
        }
    }
}
