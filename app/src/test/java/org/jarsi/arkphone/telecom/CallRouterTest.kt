package org.jarsi.arkphone.telecom

import android.Manifest
import android.net.Uri
import android.telecom.PhoneAccountHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.data.SettingsRepository
import org.jarsi.arkphone.data.model.Settings
import org.jarsi.arkphone.testing.FakeArkLinkRepository
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.jarsi.arkphone.testing.FakeSettingsRepository
import org.jarsi.arkphone.testing.FakeSimAccountRepository
import org.jarsi.arkphone.testing.FakeVoipCallGateway
import org.jarsi.arkphone.voip.ArkLinkCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Optional

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CallRouterTest {

    private val placed = mutableListOf<Pair<Uri, PhoneAccountHandle?>>()
    private val links = FakeArkLinkRepository()
    private val gateway = FakeVoipCallGateway()

    private suspend fun router(
        settings: Settings = Settings(),
        withGateway: Boolean = true,
        scope: CoroutineScope,
    ): CallRouter {
        val settingsCache = SettingsCache(FakeSettingsRepository(settings), scope)
        settingsCache.await()
        val linkCache = ArkLinkCache(links, scope)
        linkCache.await()
        val phoneCaller = PhoneCaller(
            permissionChecker = FakePermissionChecker().apply {
                grant(Manifest.permission.CALL_PHONE)
            },
            simAccountRepository = FakeSimAccountRepository(),
            settingsCache = settingsCache,
            callPlacer = { uri, accountHandle -> placed += uri to accountHandle },
        )
        return CallRouter(
            phoneCaller = phoneCaller,
            settingsCache = settingsCache,
            linkCache = linkCache,
            voipCallGateway = if (withGateway) Optional.of(gateway) else Optional.empty(),
            emergencyNumbers = { it == "112" },
        )
    }

    private suspend fun givenLink() {
        links.link("+358 44 5552841", "ARK-BBBB-BBBB", "Jarsi", "pk", 1_000L)
    }

    @Test
    fun aLinkCannotWinBeforeSettingsLoadAndTheDefaultValueStillEmits() = runTest {
        givenLink()
        val pending = MutableSharedFlow<Settings>()
        val settings = SettingsCache(object : SettingsRepository by FakeSettingsRepository() {
            override val settings = pending
        }, backgroundScope)
        val cached = ArkLinkCache(links, backgroundScope)
        cached.await()
        val phone = PhoneCaller(
            FakePermissionChecker().apply { grant(Manifest.permission.CALL_PHONE) },
            FakeSimAccountRepository(), settings,
        ) { uri, sim -> placed += uri to sim }
        val router = CallRouter(phone, settings, cached, Optional.of(gateway)) { false }
        val number = "044 555 2841"
        assertEquals(null, router.currentRoutes.arkLinkFor(number))
        assertTrue(router.placeCall(number))
        assertEquals(number, placed.single().first.schemeSpecificPart)
        pending.emit(Settings())
        val predicted = router.routes.first().arkLinkFor(number)
        assertTrue(router.placeCall(number))
        assertEquals(predicted, gateway.started.single())
        assertTrue(router.placeCall(number, viaInternetAllowed = false))
        assertEquals(2, placed.size)
        assertEquals(1, gateway.started.size)
    }

    @Test
    fun anEmergencyNumberNeverTouchesTheVoipPath() = runTest {
        links.link("112", "ARK-BBBB-BBBB", "Oops", "pk", 1_000L)
        val router = router(scope = backgroundScope)
        assertEquals(null, router.currentRoutes.arkLinkFor("112"))
        assertTrue(router.placeCall("112"))
        assertEquals("112", placed.single().first.schemeSpecificPart)
        assertTrue(gateway.started.isEmpty())
    }

    @Test
    fun aUssdCodeNeverTouchesTheVoipPath() = runTest {
        givenLink()
        val router = router(scope = backgroundScope)
        val code = "*0445552841#"
        assertEquals(null, router.currentRoutes.arkLinkFor(code))
        assertTrue(router.placeCall(code))
        assertEquals(code, placed.single().first.schemeSpecificPart)
        assertTrue(gateway.started.isEmpty())
    }

    @Test
    fun anUnlinkedNumberGoesStraightToTheCarrier() = runTest {
        val router = router(scope = backgroundScope)
        assertEquals(null, router.currentRoutes.arkLinkFor("+358 40 1112223"))
        assertTrue(router.placeCall("+358 40 1112223"))
        assertEquals("+358 40 1112223", placed.single().first.schemeSpecificPart)
        assertTrue(gateway.started.isEmpty())
    }

    @Test
    fun aLinkedNumberIsHandedToTheVoipGateway() = runTest {
        givenLink()
        val router = router(scope = backgroundScope)
        val predicted = router.currentRoutes.arkLinkFor("044 555 2841")
        assertTrue(router.placeCall("044 555 2841"))
        assertEquals(predicted, gateway.started.single())
        assertEquals("ARK-BBBB-BBBB", gateway.started.single().code)
        assertTrue(placed.isEmpty())
    }

    @Test
    fun missingMicrophonePermissionSelectsTheCarrierWithoutAttemptingArk() = runTest {
        givenLink()
        gateway.microphoneGranted = false
        val router = router(scope = backgroundScope)
        val number = "044 555 2841"
        assertEquals(null, router.currentRoutes.arkLinkFor(number))
        assertEquals(null, router.routes.first().arkLinkFor(number))
        assertTrue(router.placeCall(number))
        assertTrue(gateway.started.isEmpty())
        assertEquals(number, placed.single().first.schemeSpecificPart)
    }

    @Test
    fun aTapRechecksTheMicrophoneAfterAnArkRouteWasShown() = runTest {
        givenLink()
        val router = router(scope = backgroundScope)
        val number = "044 555 2841"
        assertEquals("ARK-BBBB-BBBB", router.currentRoutes.arkLinkFor(number)?.code)
        gateway.microphoneGranted = false
        assertTrue(router.placeCall(number))
        assertTrue(gateway.started.isEmpty())
        assertEquals(number, placed.single().first.schemeSpecificPart)
    }

    @Test
    fun theGatewaysFallbackPlacesTheCarrierCall() = runTest {
        givenLink()
        val router = router(scope = backgroundScope)
        router.placeCall("044 555 2841")
        gateway.lastFallback!!()
        assertEquals("044 555 2841", placed.single().first.schemeSpecificPart)
    }

    @Test
    fun aRefusedVoipAttemptBecomesACarrierCallImmediately() = runTest {
        givenLink()
        gateway.accept = false
        val router = router(scope = backgroundScope)
        assertTrue(router.placeCall("044 555 2841"))
        assertEquals("044 555 2841", placed.single().first.schemeSpecificPart)
    }

    @Test
    fun aThrowingGatewayStillPlacesAPhoneCall() = runTest {
        givenLink()
        gateway.throwOnStart = true
        val router = router(scope = backgroundScope)
        assertTrue(router.placeCall("044 555 2841"))
        assertEquals("044 555 2841", placed.single().first.schemeSpecificPart)
    }

    @Test
    fun theMasterSwitchKeepsLinksButStopsRouting() = runTest {
        givenLink()
        val router = router(
            settings = Settings(arkInternetCallsEnabled = false),
            scope = backgroundScope,
        )
        assertEquals(null, router.currentRoutes.arkLinkFor("044 555 2841"))
        assertTrue(router.placeCall("044 555 2841"))
        assertTrue(gateway.started.isEmpty())
        assertEquals("044 555 2841", placed.single().first.schemeSpecificPart)
    }

    @Test
    fun aBuildWithoutTheEngineRoutesEverythingToTheCarrier() = runTest {
        givenLink()
        val router = router(withGateway = false, scope = backgroundScope)
        assertEquals(null, router.currentRoutes.arkLinkFor("044 555 2841"))
        assertTrue(router.placeCall("044 555 2841"))
        assertEquals("044 555 2841", placed.single().first.schemeSpecificPart)
    }

    @Test
    fun emergencyAndUssdNumbersAreUntouched() = runTest {
        givenLink()
        val router = router(scope = backgroundScope)
        assertTrue(router.placeCall("112"))
        assertTrue(router.placeCall("*#06#"))
        assertTrue(gateway.started.isEmpty())
        assertEquals(listOf("112", "*#06#"), placed.map { it.first.schemeSpecificPart })
    }

    @Test
    fun aBlankNumberIsStillNotCalled() = runTest {
        val router = router(scope = backgroundScope)
        assertFalse(router.placeCall("  "))
        assertTrue(placed.isEmpty())
    }

    @Test
    fun voicemailNeverGoesOverTheInternet() = runTest {
        givenLink()
        val router = router(scope = backgroundScope)
        assertTrue(router.placeVoicemailCall())
        assertEquals("voicemail", placed.single().first.scheme)
        assertTrue(gateway.started.isEmpty())
    }
}
