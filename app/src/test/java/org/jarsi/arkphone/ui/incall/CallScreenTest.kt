package org.jarsi.arkphone.ui.incall

import android.graphics.Bitmap
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import org.jarsi.arkphone.looks.LoadedLook
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jarsi.arkphone.telecom.CallInfo
import org.jarsi.arkphone.telecom.CallStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CallScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test fun holdFollowsTheForegroundCall() = checkHold(null)

    @Test fun holdFollowsTheForegroundCallWithColour() = checkHold(LoadedLook("taivas", null))

    @Test fun holdFollowsTheForegroundCallWithPicture() {
        val white = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        checkHold(LoadedLook(null, white))
    }

    private fun checkHold(look: LoadedLook?) {
        val carrier = ringingCall("Caller").copy(status = CallStatus.ACTIVE)
        val ark = carrier.copy(id = "ark", viaArkCall = true)
        val front = mutableStateOf(carrier)
        val presses = mutableListOf<String>()
        val actions = object : InCallActions by noOpActions {
            override fun onToggleHold() { presses += front.value.id }
        }
        lateinit var view: View
        composeRule.setContent {
            view = LocalView.current
            CallScreen(InCallUiState(call = front.value, look = look), actions)
        }
        val hold = composeRule.onNodeWithContentDescription("Hold")
        val bounds = hold.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot()
        hold.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf(carrier.id), presses)
            assertEquals(HapticFeedbackConstants.VIRTUAL_KEY, shadowOf(view).lastHapticFeedbackPerformed())
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        for (status in listOf(CallStatus.DIALING, CallStatus.ACTIVE)) {
            front.value = ark.copy(status = status)
            assertEquals(bounds, hold.assertIsDisplayed().assertIsNotEnabled().getUnclippedBoundsInRoot())
            hold.performTouchInput { click() }
            composeRule.runOnIdle {
                assertEquals(listOf(carrier.id), presses)
                assertEquals(HapticFeedbackConstants.LONG_PRESS, shadowOf(view).lastHapticFeedbackPerformed())
            }
            for (label in listOf("Mute", "Speaker", "Keypad", "End call")) {
                composeRule.onNodeWithContentDescription(label).assertIsEnabled()
            }
        }
        front.value = carrier.copy(status = CallStatus.HOLDING)
        hold.assertIsEnabled().performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(listOf(carrier.id, carrier.id), presses) }
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun normalSizePreservesTheOriginalBottomSpacingWithAndWithoutALook() {
        val state = mutableStateOf(InCallUiState(call = ringingCall("Helper")))
        composeRule.setContent {
            Box(Modifier.fillMaxSize().systemBarsPadding().testTag("usable")) {
                CallScreen(state.value, noOpActions)
            }
        }
        val bottom = composeRule.onNodeWithTag("usable").getUnclippedBoundsInRoot().bottom
        for (status in listOf(CallStatus.RINGING, CallStatus.ACTIVE)) {
            val labels = if (status == CallStatus.RINGING) listOf("Answer", "Decline") else listOf("End call")
            for (look in listOf(null, LoadedLook("meri", null), LoadedLook("taivas", null))) {
                state.value = InCallUiState(call = ringingCall("Helper").copy(status = status), look = look)
                for (label in labels) {
                    val bounds = composeRule.onNodeWithContentDescription(label).assertIsDisplayed().getUnclippedBoundsInRoot()
                    assertEquals("$label, $look", 96f, (bottom - bounds.bottom).value, 1f)
                    assertEquals(72f, (bounds.bottom - bounds.top).value, 1f)
                }
            }
        }
    }

    @Test fun ambiguousArkIdentityStillShowsTheLinkedNumber() {
        composeRule.setContent {
            CallScreen(InCallUiState(call = ringingCall("Nickname").copy(viaArkCall = true, canIdentify = false)), noOpActions)
        }
        composeRule.onNodeWithText("Nickname").assertExists()
        composeRule.onNodeWithText("0401234567").assertExists()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h568dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun primaryButtonsStayVisibleAndWorkAtDoubleFontSize() {
        val state = mutableStateOf(InCallUiState(call = ringingCall("A long contact name"), simLabel = "Work"))
        val pressed = mutableListOf<String>()
        val actions = object : InCallActions by noOpActions {
            override fun onReject() { pressed += "decline" }
            override fun onAnswer() { pressed += "answer" }
            override fun onHangUp() { pressed += "end" }
        }
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                CallScreen(state.value, actions)
            }
        }
        for (label in listOf("Answer", "Decline")) {
            composeRule.onNodeWithContentDescription(label).assertIsDisplayed()
                .assertHeightIsAtLeast(72.dp).performTouchInput { click() }
        }
        for (keypad in listOf(false, true)) {
            state.value = state.value.copy(call = state.value.call!!.copy(status = CallStatus.ACTIVE), showKeypad = keypad)
            composeRule.onNodeWithContentDescription("End call").assertIsDisplayed()
                .assertHeightIsAtLeast(56.dp).performTouchInput { click() }
        }
        assertEquals(listOf("answer", "decline", "end", "end"), pressed)
    }

    @Test
    fun arkNameFromContactsWinsAndNumberHasItsOwnLine() {
        composeRule.setContent {
            CallScreen(InCallUiState(call = ringingCall("nickname").copy(viaArkCall = true),
                callerDisplayName = "Helper", callerContactId = 23), noOpActions)
        }
        composeRule.onNodeWithText("Helper").assertExists()
        composeRule.onNodeWithText("0401234567").assertExists()
        composeRule.onNodeWithText("nickname").assertDoesNotExist()
    }

    @Test
    fun hiddenDigitsAreNotDrawnAndALiveAvatarStillOpensTheContact() {
        val allowed = mutableStateOf(false)
        var opened: Long? = null
        composeRule.setContent {
            CallScreen(InCallUiState(call = ringingCall(if (allowed.value) "Alice" else null)
                .copy(canIdentify = allowed.value), callerContactId = if (allowed.value) 23L else null), noOpActions) {
                opened = it
            }
        }
        composeRule.onNodeWithText("0401234567").assertDoesNotExist()
        allowed.value = true
        composeRule.onNodeWithTag("callerAvatar").performClick()
        assertEquals(23L, opened)
    }

    @Test
    fun previewHasNoActionOrContactTargets() {
        val active = mutableStateOf(false)
        composeRule.setContent {
            val status = if (active.value) CallStatus.ACTIVE else CallStatus.RINGING
            CallScreen(InCallUiState(call = ringingCall("Helper").copy(status = status, viaArkCall = true),
                callerContactId = 12), actions = null)
        }
        for (ongoing in listOf(false, true)) {
            active.value = ongoing
            composeRule.onNodeWithText("ARK call").assertExists()
            composeRule.onNodeWithText("0401234567").assertExists()
            composeRule.onNodeWithContentDescription(if (ongoing) "End call" else "Answer").assertExists()
            assertEquals(0, composeRule.onAllNodes(androidx.compose.ui.test.hasClickAction(), useUnmergedTree = true)
                .fetchSemanticsNodes().size)
        }
    }

    @Test
    fun openingKeypadShowsDigitRow() {
        composeRule.setContent {
            CallScreen(
                uiState = InCallUiState(call = ringingCall("Caller").copy(status = CallStatus.ACTIVE), showKeypad = true),
                actions = noOpActions,
            )
        }
        composeRule.onNodeWithTag("dtmfDigits").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h568dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keypadReopensAtNewestDigitsAndLeavesRoomForCallControls() {
        val digits = "1234567890*#".repeat(12)
        val state = mutableStateOf(InCallUiState(
            call = ringingCall("Caller").copy(status = CallStatus.ACTIVE), dtmfDigits = digits,
        ))
        val actions = object : InCallActions by noOpActions {
            override fun onToggleKeypad() { state.value = state.value.copy(showKeypad = !state.value.showKeypad) }
        }
        composeRule.setContent { CallScreen(state.value, actions) }
        val row = composeRule.onNodeWithTag("dtmfDigits")
        val toggle = composeRule.onNodeWithContentDescription("Keypad")
        row.assertDoesNotExist()
        repeat(2) {
            toggle.performClick()
            row.assertIsDisplayed()
            composeRule.onNodeWithText(digits).assertExists()
            val range = row.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
            org.junit.Assert.assertTrue("expected horizontal overflow: ${range.maxValue()}", range.maxValue() > 0)
            org.junit.Assert.assertTrue("expected newest digits at scroll origin", range.reverseScrolling)
            assertEquals(0f, range.value())
            composeRule.onNodeWithText("Caller").assertIsDisplayed()
            composeRule.onNodeWithText("#").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("End call").assertIsDisplayed()
            toggle.performClick()
            row.assertDoesNotExist()
        }
    }

    private val noOpActions = object : InCallActions {
        override fun onAnswer() {}
        override fun onReject() {}
        override fun onHangUp() {}
        override fun onToggleMute() {}
        override fun onToggleSpeaker() {}
        override fun onToggleHold() {}
        override fun onToggleKeypad() {}
        override fun onDtmf(digit: Char) {}
        override fun onSilence() {}
        override fun onRejectWithMessage(message: String) {}
    }

    @Test
    fun unknownCallerShowsTheWarningTag() {
        composeRule.setContent {
            CallScreen(
                uiState = InCallUiState(call = ringingCall(null), knownCaller = false),
                actions = noOpActions,
            )
        }
        composeRule.onNodeWithText("Unknown number").assertExists()
    }

    @Test
    fun silenceButtonSilences() {
        var silenced = 0
        val actions = object : InCallActions by noOpActions {
            override fun onSilence() {
                silenced++
            }
        }
        composeRule.setContent {
            CallScreen(
                uiState = InCallUiState(call = ringingCall("Matti")),
                actions = actions,
            )
        }
        composeRule.onNodeWithText("Silence").performClick()
        assertEquals(1, silenced)
        assertEquals(1, ShadowLog.getLogsForTag("ArkPhone")
            .count { it.msg == "Ring silence source=button" })
    }

    @Test
    fun rejectWithMessagePicksACannedReply() {
        var message: String? = null
        val actions = object : InCallActions by noOpActions {
            override fun onRejectWithMessage(value: String) {
                message = value
            }
        }
        composeRule.setContent {
            CallScreen(
                uiState = InCallUiState(call = ringingCall("Matti")),
                actions = actions,
            )
        }
        composeRule.onNodeWithText("Message").performClick()
        composeRule.onNodeWithText("I'll call you soon.").performClick()
        assertEquals("I'll call you soon.", message)
    }

    private fun ringingCall(name: String?) =
        CallInfo("call-1", "0401234567", name, CallStatus.RINGING, null)

    @Test
    fun namedCallerGetsALetterAvatar() {
        composeRule.setContent {
            CallScreen(
                uiState = InCallUiState(call = ringingCall("Matti")),
                actions = noOpActions,
            )
        }
        composeRule.onNodeWithTag("callerAvatar").assertIsDisplayed()
        composeRule.onNodeWithText("M").assertIsDisplayed()
    }

    @Test
    fun unknownCallerStillShowsAnAvatar() {
        composeRule.setContent {
            CallScreen(
                uiState = InCallUiState(call = ringingCall(name = null)),
                actions = noOpActions,
            )
        }
        composeRule.onNodeWithTag("callerAvatar").assertIsDisplayed()
    }
}
