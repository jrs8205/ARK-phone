package org.jarsi.arkphone.ui

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Optional
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.data.model.CallType
import org.jarsi.arkphone.data.model.Contact
import org.jarsi.arkphone.data.model.ContactDetails
import org.jarsi.arkphone.data.model.LabeledField
import org.jarsi.arkphone.telecom.CallRouter
import org.jarsi.arkphone.telecom.PhoneCaller
import org.jarsi.arkphone.testing.FakeArkLinkRepository
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.jarsi.arkphone.testing.FakeSettingsRepository
import org.jarsi.arkphone.testing.FakeSimAccountRepository
import org.jarsi.arkphone.testing.FakeVoipCallGateway
import org.jarsi.arkphone.ui.contactcard.ContactCardContent
import org.jarsi.arkphone.ui.contactcard.ContactCardUiState
import org.jarsi.arkphone.ui.contacts.ContactsContent
import org.jarsi.arkphone.ui.contacts.ContactsUiState
import org.jarsi.arkphone.ui.detail.CallDetailContent
import org.jarsi.arkphone.ui.detail.CallDetailUiState
import org.jarsi.arkphone.ui.home.HomeContent
import org.jarsi.arkphone.ui.recents.GroupedCallLogEntry
import org.jarsi.arkphone.ui.recents.RecentsUiState
import org.jarsi.arkphone.ui.theme.ArkPhoneTheme
import org.jarsi.arkphone.voip.ArkLink
import org.jarsi.arkphone.voip.ArkLinkCache
import org.jarsi.arkphone.voip.arkLinkKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w360dp-h900dp")
class CallRouteUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings = FakeSettingsRepository()
    private val links = FakeArkLinkRepository()
    private val gateway = FakeVoipCallGateway()
    private val number = "0401234567"
    private val contact = Contact(1, "Alice", number, null, false)

    @After
    fun tearDown() = scope.cancel()

    private fun link(target: String) = ArkLink(arkLinkKey(target), target, "ARK-BBBB-BBBB", "Alice", "pk", 1L)

    private fun show(
        withGateway: Boolean = true,
        onCarrierCall: (String) -> Unit = { error("Unexpected carrier call") },
        content: @Composable (CallRouter) -> Unit,
    ) {
        val cache = SettingsCache(settings, scope)
        val caller = PhoneCaller(
            FakePermissionChecker().apply { grant(Manifest.permission.CALL_PHONE) },
            FakeSimAccountRepository(), cache,
        ) { uri, _ -> onCarrierCall(uri.schemeSpecificPart) }
        val router = CallRouter(caller, cache, ArkLinkCache(links, scope),
            if (withGateway) Optional.of(gateway) else Optional.empty(), { it == "112" })
        compose.setContent { ArkPhoneTheme(router) { content(router) } }
    }

    private fun assertArkButton() {
        compose.onNode(hasText("ARK call") and hasContentDescription(
            "ARK call over the internet. If the connection fails, your phone places a regular call.",
        )).assertIsDisplayed()
    }

    @Test
    fun detailTracksLinkSettingAndNumberIncludingEmergencyAndUssd() {
        val target = mutableStateOf(number)
        show { router ->
            val current = target.value
            CallDetailContent(CallDetailUiState(number = current, loading = false),
                {}, { router.placeCall(current) }, {}, {}, {}, {}, {})
        }
        compose.onNodeWithText("Call").assertIsDisplayed()
        compose.runOnIdle { links.state.value = listOf(link("+358 40 1234567"), link("112")) }
        assertArkButton()
        compose.onNodeWithText("ARK call").performClick()
        assertEquals(arkLinkKey(number), gateway.started.single().numberKey)
        compose.runOnIdle { settings.state.value = settings.state.value.copy(arkInternetCallsEnabled = false) }
        compose.onNodeWithText("Call").assertIsDisplayed()
        compose.runOnIdle { settings.state.value = settings.state.value.copy(arkInternetCallsEnabled = true) }
        assertArkButton()
        for (invalid in listOf("112", "*$number#", "0501234567")) {
            compose.runOnIdle { target.value = invalid }
            compose.onNodeWithText("Call").assertIsDisplayed()
        }
    }

    @Test
    fun linkedDetailWithoutMicrophonePermissionShowsCallAndDialsTheCarrier() {
        val carrierCalls = mutableListOf<String>()
        links.state.value = listOf(link(number))
        gateway.microphoneGranted = false
        show(onCarrierCall = { carrierCalls += it }) { router ->
            CallDetailContent(CallDetailUiState(number = number, loading = false),
                {}, { router.placeCall(number) }, {}, {}, {}, {}, {})
        }
        compose.onNodeWithText("ARK call").assertDoesNotExist()
        compose.onNodeWithText("Call").assertIsDisplayed().performClick()
        assertEquals(listOf(number), carrierCalls)
        assertTrue(gateway.started.isEmpty())
    }

    private fun changeMicrophoneWhilePaused(granted: Boolean) {
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.STARTED)
        gateway.microphoneGranted = granted
        scenario.moveToState(Lifecycle.State.RESUMED)
    }

    @Test
    fun cardRechecksMicrophoneOnResumeWithoutALinkOrSettingsChange() {
        links.state.value = listOf(link(number))
        gateway.microphoneGranted = false
        show {
            val details = ContactDetails(1, "Alice", null, false, phones = listOf(LabeledField(number, null)))
            ContactCardContent(ContactCardUiState(loading = false, details = details), {})
        }
        compose.onNodeWithText("Call").assertIsDisplayed()
        changeMicrophoneWhilePaused(granted = true)
        assertArkButton()
        changeMicrophoneWhilePaused(granted = false)
        compose.onNodeWithText("Call").assertIsDisplayed()
    }

    @Test
    fun rowsShareOneMicrophoneCheckOnResume() {
        links.state.value = listOf(link(number))
        show {
            ContactsContent(ContactsUiState(loading = false, favorites = listOf(contact),
                frequent = listOf(contact), others = listOf(contact)), {}, {}, {})
        }
        compose.onAllNodesWithContentDescription("ARK call").assertCountEquals(3)
        val checks = gateway.permissionChecks
        changeMicrophoneWhilePaused(granted = false)
        compose.onAllNodesWithContentDescription("Call").assertCountEquals(3)
        assertEquals(checks + 1, gateway.permissionChecks)
        changeMicrophoneWhilePaused(granted = true)
        compose.onAllNodesWithContentDescription("ARK call").assertCountEquals(3)
        assertEquals(checks + 2, gateway.permissionChecks)
    }

    @Test
    fun linkedNumberWithoutGatewayStillOffersCall() {
        links.state.value = listOf(link(number))
        show(withGateway = false) { CallDetailContent(CallDetailUiState(number = number, loading = false),
            {}, {}, {}, {}, {}, {}, {}) }
        compose.onNodeWithText("Call").assertIsDisplayed()
    }

    @Test
    fun cardUsesTheFirstPhoneForBothTheLabelAndTheTap() {
        val phones = mutableStateOf(listOf(LabeledField("0501234567", null), LabeledField(number, null)))
        links.state.value = listOf(link(number))
        show { router ->
            val details = ContactDetails(1, "Alice", null, false, phones = phones.value)
            ContactCardContent(ContactCardUiState(loading = false, details = details), {},
                onCall = { router.placeCall(it) })
        }
        compose.onNodeWithText("Call").assertIsDisplayed()
        compose.runOnIdle { phones.value = phones.value.reversed() }
        assertArkButton()
        compose.onNodeWithText("ARK call").performClick()
        assertEquals(number, gateway.started.single().number)
        compose.runOnIdle { links.state.value = emptyList() }
        compose.onNodeWithText("Call").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "pl-w320dp-h900dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowCardWrapsTheLongArkLabelAndMessageWithoutOverlap() {
        links.state.value = listOf(link(number))
        show {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                val details = ContactDetails(1, "Alice", null, false, phones = listOf(LabeledField(number, null)))
                ContactCardContent(ContactCardUiState(loading = false, details = details), {})
            }
        }
        val call = compose.onNodeWithText("Połączenie ARK").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val message = compose.onNodeWithText("Wiadomość").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Call $call, message $message", call.bottom <= message.top)
        assertEquals(call.center.x, message.center.x, 1f)
    }

    @Test
    fun recentsAndHomeSearchUpdateWithoutChangingTheWhatsAppIcon() {
        val row = CallLogEntry(7, number, null, CallType.INCOMING, 1000, 0)
        val entries = listOf(GroupedCallLogEntry(row), GroupedCallLogEntry(row.copy(id = 8, source = CallSource.WHATSAPP)))
        show {
            HomeContent(
                contacts = ContactsUiState(loading = false, others = listOf(contact)),
                recentsUiState = RecentsUiState(loading = false, entries = entries, query = "Alice"),
                onCall = {},
                onRequestPermissions = {},
            )
        }
        compose.onAllNodesWithContentDescription("Call").assertCountEquals(2)
        compose.runOnIdle { links.state.value = listOf(link(number)) }
        compose.onAllNodesWithContentDescription("ARK call").assertCountEquals(2)
        compose.onNodeWithContentDescription("Call on WhatsApp").assertIsDisplayed()
        compose.runOnIdle { links.state.value = emptyList() }
        compose.onAllNodesWithContentDescription("Call").assertCountEquals(2)
    }

    @Test
    fun favoriteFrequentAndAllContactsFollowTheSwitch() {
        links.state.value = listOf(link(number))
        show {
            ContactsContent(ContactsUiState(loading = false, favorites = listOf(contact),
                frequent = listOf(contact), others = listOf(contact)), {}, {}, {})
        }
        compose.onAllNodesWithContentDescription("ARK call").assertCountEquals(3)
        compose.runOnIdle { settings.state.value = settings.state.value.copy(arkInternetCallsEnabled = false) }
        compose.onAllNodesWithContentDescription("Call").assertCountEquals(3)
    }
}
