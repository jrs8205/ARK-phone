package org.jarsi.arkphone.ui.dialpad

import android.content.*
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.jarsi.arkphone.data.FakeTelephonyProvider
import org.jarsi.arkphone.data.MessageTemplateRepository
import org.jarsi.arkphone.messaging.MessagingNavigator
import org.jarsi.arkphone.testing.*
import org.jarsi.arkphone.ui.conversation.ConversationActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ContentProviderController
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jarsi.arkphone.data.MessageTemplate
import org.jarsi.arkphone.data.model.Contact
import org.jarsi.arkphone.telecom.*
import org.jarsi.arkphone.ui.theme.ArkPhoneTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w320dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DialpadMessagingTest {
    @get:Rule val compose = createComposeRule()
    private val personal = WHATSAPP_PACKAGE
    private val business = WHATSAPP_BUSINESS_PACKAGE
    private val both = setOf(personal, business)
    private val emergency = EmergencyNumbers { it == "112" }
    private fun target(number: String, region: String? = "FI", apps: Set<String> = both) =
        dialpadTarget(number, emergency, region) { intent ->
            intent.`package`?.takeIf { it in apps }?.let { if (it == personal) "Personal" else "Work" }
        }

    @Test fun onlyPlainNonEmergencyNumbersAndCompleteInternationalDestinations() {
        for (invalid in listOf("", " + ", "1", "12", "1 1-2", "*#06#", "*#*#4636#*#*", "*100#",
            "+358401234567,1", "0401234567;2", "040A123", "++123", "12+3")) {
            assertNull(invalid, target(invalid))
        }
        assertNull(dialpadTarget("0401234567", EmergencyNumbers { error("offline") }, "FI") { "App" })
        for (short in listOf("040 12", "16400", "116117", "+3584012", "003584012", "123")) {
            val sms = requireNotNull(target(short))
            assertTrue("$short mapped to ${sms.chats}", sms.chats.isEmpty())
        }
        fun digits(input: String, iso: String?) = target(input, iso)?.chats?.firstOrNull()?.uri?.lastPathSegment
        for (form in listOf("040 1234567", "+358 40 1234567", "00358 40 1234567")) {
            assertEquals(form, "358401234567", digits(form, "FI"))
        }
        assertEquals("46701234567", digits("+46 70 123 45 67", null))
        assertEquals("46701234567", digits("0046 70 123 45 67", null))
        assertEquals("46701234567", digits("070 123 45 67", "se"))
        assertEquals("4930123456", digits("030 123456", "DE"))
        assertFalse(digits("040 1234567", "SE").orEmpty().startsWith("358"))
        assertNull(digits("0401234567", null))
        assertNull(digits("0401234567", ""))
        assertEquals("3584012", chatDigits("040 12", "FI"))
        assertEquals("16400", target("١٦٤٠٠")?.sms)
        assertNull(target("١١٢"))
    }

    @Test fun installedVariantsAndEncodedTextArePackageScoped() {
        for (apps in listOf(emptySet(), setOf(personal), setOf(business), both)) {
            val result = requireNotNull(target("040 1234567", apps = apps))
            assertEquals("0401234567", result.sms)
            assertEquals(apps, result.chats.map { it.packageName }.toSet())
            for (link in result.chats) {
                assertEquals("https://wa.me/358401234567", link.intent().dataString)
                for (text in listOf("Olen tulossa, olen siellä noin 10 minuutin päästä.",
                    "Äiti & isä + 1\nå 🙂 #1 100 %")) {
                    val intent = link.withText(text).intent()
                    assertEquals(Intent.ACTION_VIEW, intent.action)
                    assertEquals(link.packageName, intent.`package`)
                    assertEquals(listOf(text), intent.data!!.getQueryParameters("text"))
                    assertNull(intent.data!!.fragment)
                }
            }
        }
    }

    private val number = "0401234567"
    private val field = TextFieldState(number)
    private val chosen = mutableStateOf(target(number))
    private val messages = mutableListOf<Pair<String, String?>>()
    private val intents = mutableListOf<Intent>()
    private val rows = listOf(MessageTemplate("1", "On my way", "Nearly there\n🙂"))

    private fun show(templates: List<MessageTemplate>, scale: Float = 1f, fail: Boolean = false) {
        compose.setContent {
            val base = LocalContext.current
            val context = remember { object : ContextWrapper(base) {
                override fun startActivity(intent: Intent) {
                    intents += intent
                    if (fail) throw ActivityNotFoundException()
                }
            } }
            CompositionLocalProvider(LocalContext provides context,
                LocalDensity provides Density(LocalDensity.current.density, scale)) {
                DialpadContent(DialpadUiState(), field, "FI", {}, {}, {}, {},
                    target = chosen.value, templates = templates, onSms = { n, text -> messages += n to text })
            }
        }
    }

    private fun button(label: String) = compose.onNodeWithContentDescription(label)

    @Test fun columnsMatchAtDoubleScaleAndTheCallTargetDoesNotMove() {
        show(emptyList(), 2f)
        val buttons = listOf("SMS", "Call", "WhatsApp").map {
            button(it).assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                .fetchSemanticsNode().boundsInRoot
        }
        assertTrue(buttons.zipWithNext().all { (a,b) -> a.right <= b.left })
        listOf("*", "0", "#").forEachIndexed { index, key ->
            val rect = compose.onNodeWithText(key).fetchSemanticsNode().boundsInRoot
            assertEquals(rect.center.x, buttons[index].center.x, 1f)
        }
        compose.runOnIdle { chosen.value = target(number, apps = emptySet()) }
        button("WhatsApp").assertDoesNotExist()
        button("SMS").assertExists()
        assertEquals(buttons[1], button("Call").fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { chosen.value = null }
        button("SMS").assertDoesNotExist()
        assertEquals(buttons[1], button("Call").fetchSemanticsNode().boundsInRoot)
    }

    @Test fun oneSheetForBothAppsAndTemplatesAndNoAutomaticSend() {
        show(rows)
        button("WhatsApp").performClick()
        compose.onNodeWithText("Work").performClick()
        assertTrue(intents.isEmpty())
        compose.onNodeWithText("Open chat").assertExists()
        compose.onNodeWithText("On my way").performClick()
        compose.runOnIdle {
            assertEquals(business, intents.single().`package`)
            assertEquals(rows.single().text, intents.single().data!!.getQueryParameter("text"))
        }
        button("SMS").performClick()
        compose.onNodeWithText("Empty message").performClick()
        button("SMS").performClick()
        compose.onNodeWithText("On my way").performClick()
        compose.runOnIdle {
            assertEquals(listOf(number to null, number to rows.single().text), messages)
            assertEquals(number, field.text.toString())
        }
    }

    @Test fun noTemplatesOpensDirectlyExceptForTwoAppsAndFailureNeverFallsBack() {
        show(emptyList(), fail = true)
        button("SMS").performClick()
        button("WhatsApp").performClick()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithText("Personal").performClick()
        compose.runOnIdle {
            assertEquals(number to null, messages.single())
            assertEquals(personal, intents.single().`package`)
            assertEquals("Could not open the app", ShadowToast.getTextOfLatestToast())
            chosen.value = target(number, apps = setOf(business))
        }
        button("WhatsApp").performClick()
        compose.runOnIdle {
            assertEquals(listOf(personal, business), intents.map { it.`package` })
            assertEquals(number, field.text.toString())
        }
    }

    @Test fun contactSelectionUsesTheSameRuleAsUnsavedInput() {
        val saved = Contact(1L, "Someone", "040 123-4567", null, false)
        val suggestion = DialpadMatcher.filter(listOf(saved), "766").single()
        assertEquals(target(number), target(suggestion.phoneNumber!!))
    }

    @Test fun realFieldOpensSmsForTheCurrentNumberAndLeavesEmergencyCallsAlone() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val provider = ContentProviderController.of(FakeTelephonyProvider()).create("mms-sms").get()
        val repo = MessageTemplateRepository(InMemoryPreferencesDataStore())
        runBlocking { repo.save(null, "Travel", "Almost there") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val actions = DialpadMessaging(app, Dispatchers.Unconfined, emergency, FakeSmsRole(true),
            FakePermissionChecker().apply { grant(android.Manifest.permission.READ_SMS) },
            MessagingNavigator(app, scope, Dispatchers.Unconfined), repo)
        val vm = DialpadViewModel(FakeContactsRepository(), FakeSpeedDialRepository(), FakeCallLogRepository(),
            { "FI" }, Dispatchers.Default, FakeDialpadTelephony(), actions)
        val calls = mutableListOf<String>()
        try {
            compose.setContent { DialpadScreen(onCall = { calls += it }, viewModel = vm, initialNumber = number) }
            compose.waitUntil(5000) { compose.onAllNodesWithContentDescription("SMS").fetchSemanticsNodes().isNotEmpty() }
            button("SMS").performClick()
            compose.onNodeWithText("Travel").performClick()
            compose.runOnIdle {
                assertEquals(listOf(listOf(number)), provider.threadLookups)
                assertEquals("Almost there", shadowOf(app).nextStartedActivity
                    .getStringExtra(ConversationActivity.EXTRA_INITIAL_BODY))
                assertEquals(number, vm.field.text.toString())
                vm.setNumber("112")
            }
            button("SMS").assertDoesNotExist()
            button("WhatsApp").assertDoesNotExist()
            button("Call").performClick()
            compose.runOnIdle { assertEquals(listOf("112"), calls) }
        } finally {
            vm.viewModelScope.cancel()
            scope.cancel()
        }
    }

    @Test fun bothTilesStayDrawnButCannotActUntilTheEditedNumberIsChecked() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = shadowOf(app.packageManager)
        val chat = ComponentName(personal, "Chat")
        pm.addActivityIfNotPresent(chat)
        pm.addIntentFilterForActivity(chat, IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme("https")
            addDataAuthority("wa.me", null)
        })
        val scheduler = TestCoroutineScheduler()
        val repo = MessageTemplateRepository(InMemoryPreferencesDataStore())
        runBlocking { repo.save(null, "Travel", "Almost there") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val actions = DialpadMessaging(app, StandardTestDispatcher(scheduler), EmergencyNumbers {
            if (it == "999") error("emergency check failed")
            it == "112"
        }, FakeSmsRole(true), FakePermissionChecker().apply { grant(android.Manifest.permission.READ_SMS) },
            MessagingNavigator(app, scope, Dispatchers.Unconfined), repo)
        val vm = DialpadViewModel(FakeContactsRepository(), FakeSpeedDialRepository(), FakeCallLogRepository(),
            { "DE" }, Dispatchers.Default, FakeDialpadTelephony(), actions)
        val start = "+4930123456"
        fun finishCheck() {
            compose.runOnIdle { scheduler.runCurrent() }
            compose.waitForIdle()
        }
        fun bothVisible() {
            button("SMS").assertIsDisplayed()
            button("WhatsApp").assertIsDisplayed()
        }
        fun tapsDoNothing() {
            for (label in listOf("SMS", "WhatsApp")) {
                button(label).performClick()
                compose.onNodeWithText("Travel").assertDoesNotExist()
                assertNull(shadowOf(app).peekNextStartedActivity())
            }
        }
        try {
            compose.setContent { DialpadScreen(onCall = {}, viewModel = vm, initialNumber = start) }
            finishCheck()
            compose.waitUntil(5000) { compose.onAllNodesWithContentDescription("WhatsApp").fetchSemanticsNodes().isNotEmpty() }
            bothVisible()
            compose.runOnIdle { vm.onKey('7') }
            bothVisible()
            tapsDoNothing()
            finishCheck()
            bothVisible()
            button("WhatsApp").performClick()
            compose.onNodeWithText("Travel").performClick()
            compose.runOnIdle {
                assertEquals("49301234567", shadowOf(app).nextStartedActivity.data!!.lastPathSegment)
            }
            // Undo an edit before either check completes. The digits match the old result again.
            compose.runOnIdle { vm.onKey('*') }
            compose.runOnIdle { vm.onDelete() }
            tapsDoNothing()
            finishCheck()
            bothVisible()
            for (invalid in listOf("*", "112", "999")) {
                compose.runOnIdle {
                    if (invalid == "*") vm.onKey('*') else vm.setNumber(invalid)
                }
                tapsDoNothing()
                finishCheck()
                button("SMS").assertDoesNotExist()
                button("WhatsApp").assertDoesNotExist()
                compose.runOnIdle { vm.setNumber(start) }
                finishCheck()
                bothVisible()
            }
        } finally {
            vm.viewModelScope.cancel()
            scope.cancel()
        }
    }

    @Test @Config(sdk = [30], qualifiers = "w320dp-h800dp-notnight")
    fun whatsAppUsesTheDarkAppPaletteOnAnOlderPhoneWithALightSystem() {
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            ArkPhoneTheme {
                DialpadMessageRow(field, chosen.value, emptyList(), { _, _ -> }, targetReady = true) {}
            }
        }
        val bounds = button("WhatsApp").fetchSemanticsNode().boundsInRoot
        val pixels = compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap).apply { translate(-bounds.left, -bounds.top) })
            bitmap.asImageBitmap().toPixelMap()
        }
        assertEquals(Color(0xFF153D29), pixels[pixels.width / 8, pixels.height / 2])
        // Check the label below the glyph, allowing for antialiased edges.
        val ink = Color(0xFFC0F8CD)
        assertTrue((pixels.height * 2 / 3 until pixels.height).any { y ->
            (0 until pixels.width).any { x ->
                val color = pixels[x, y]
                kotlin.math.abs(color.red - ink.red) < .05f && kotlin.math.abs(color.green - ink.green) < .05f &&
                    kotlin.math.abs(color.blue - ink.blue) < .05f
            }
        })
    }

    @Test @Config(qualifiers = "w320dp-h640dp")
    fun clipboardTargetsFitAboveTheFieldAndDisappearWhenItHasText() {
        val empty = TextFieldState()
        var dismissed = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                DialpadContent(DialpadUiState(), empty, "FI", {}, {}, {}, {},
                    clipboard = {
                        ClipboardButtons({ empty.edit { append("0401234567") } }, { dismissed = true })
                    })
            }
        }
        val chip = compose.onNodeWithText("Paste number").assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val close = button("Dismiss clipboard suggestion").assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val fieldBounds = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue(chip.fetchSemanticsNode().boundsInRoot.bottom <= fieldBounds.top)
        assertTrue(chip.fetchSemanticsNode().boundsInRoot.right <= close.fetchSemanticsNode().boundsInRoot.left)
        close.performClick()
        assertTrue(dismissed)
        chip.performClick()
        chip.assertDoesNotExist()
        assertEquals("0401234567", empty.text.toString())
        button("Call").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w320dp-h640dp")
    fun saveIsSeventhAndKeepsFieldAndThreeAlignedActionsInTheRemainingHeight() {
        val state = DialpadUiState(
            suggestions = (1L..3L).map { Contact(it, "Contact $it", "040123$it", null, false) },
            historySuggestions = (1..3).map { HistorySuggestion("040555$it", "040555$it") },
            saveNumber = number,
        )
        val input = TextFieldState(number)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                // Reserve space for navigation and system bars on the 640 dp display.
                Box(Modifier.height(512.dp)) {
                    DialpadContent(state, input, "FI", {}, {}, {}, {}, target = target(number))
                }
            }
        }
        val list = compose.onNode(hasScrollToIndexAction())
        compose.onNodeWithText("Contact 1").assertIsDisplayed()
        list.performScrollToIndex(5)
        compose.onNodeWithText("0405553").assertIsDisplayed()
        list.performScrollToIndex(6)
        val save = compose.onNodeWithText("Add to contacts").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        val fieldBounds = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue(save.fetchSemanticsNode().boundsInRoot.bottom <= fieldBounds.top)
        listOf("SMS", "Call", "WhatsApp").forEachIndexed { index, label ->
            val rect = button(label).assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                .fetchSemanticsNode().boundsInRoot
            val key = compose.onNodeWithText(listOf("*", "0", "#")[index]).fetchSemanticsNode().boundsInRoot
            assertEquals(key.center.x, rect.center.x, 1f)
            assertTrue(key.bottom <= rect.top)
        }
        save.performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_INSERT_OR_EDIT, intent.action)
        assertEquals(number, intent.getStringExtra(android.provider.ContactsContract.Intents.Insert.PHONE))
        assertEquals(number, input.text.toString())
    }

    @Test fun noMatchesAndNoEditorReportsFailureWithoutClearingTheField() {
        val input = TextFieldState(number)
        compose.setContent {
            val context = LocalContext.current
            val missing = remember { object : ContextWrapper(context) {
                override fun startActivity(intent: Intent) {
                    intents += intent
                    throw ActivityNotFoundException()
                }
            } }
            CompositionLocalProvider(LocalContext provides missing) {
                DialpadContent(DialpadUiState(saveNumber = number), input, "FI", {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("Add to contacts").assertIsDisplayed().performClick()
        assertEquals(listOf(Intent.ACTION_INSERT_OR_EDIT, Intent.ACTION_INSERT), intents.map { it.action })
        assertEquals(ApplicationProvider.getApplicationContext<Application>()
            .getString(org.jarsi.arkphone.R.string.action_unavailable), ShadowToast.getTextOfLatestToast())
        assertEquals(number, input.text.toString())
    }
}
