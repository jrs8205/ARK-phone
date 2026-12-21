package org.jarsi.arkphone.telecom

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jarsi.arkphone.data.model.ContactAppAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class WhatsAppCallerTest {

    @Test
    fun rowMatchesByNumberAcrossFormats() {
        assertTrue(whatsAppRowMatches("+358 44 5552841", null, "358445552841", "Whatever"))
        assertTrue(whatsAppRowMatches("0445552841", null, "+358 44 5552841", null))
        assertTrue(whatsAppRowMatches("0445552841", null, "358445552841", null))
        assertFalse(whatsAppRowMatches("+46445552841", null, "358445552841", null))
        assertFalse(whatsAppRowMatches("+358 44 5552841", null, "358401112223", null))
    }

    @Test
    fun rowMatchesByNameOnlyWhenThereIsNoNumberToCompare() {
        assertTrue(whatsAppRowMatches(null, "Matti Meikäläinen", null, "Matti Meikäläinen"))
        assertFalse(whatsAppRowMatches(null, "Matti Meikäläinen", null, "Muu Nimi"))
        assertFalse(whatsAppRowMatches(null, null, null, "Matti Meikäläinen"))
    }

    @Test
    fun aRowNumberBeatsANameMatch() {
        assertFalse(
            whatsAppRowMatches("+358 44 5552841", "Matti", "358401112223", "Matti"),
        )
    }

    @Test
    fun waMeLinkKeepsOnlyDigitsOfAnInternationalNumber() {
        assertEquals("https://wa.me/358445552841", waMeUri("+358 44 555-2841", null).toString())
    }

    @Test
    fun waMeLinkAcceptsTheZeroZeroInternationalForm() {
        assertEquals("https://wa.me/358445552841", waMeUri("00358 44 5552841", null).toString())
    }

    @Test
    fun waMeLinkConvertsANationalNumberWhenTheRegionIsFinland() {
        assertEquals("https://wa.me/358401234567", waMeUri("040 1234567", "fi").toString())
    }

    @Test
    fun waMeLinkIsNotMadeForANationalNumberOutsideFinland() {
        assertEquals(null, waMeUri("040 1234567", "se"))
        assertEquals(null, waMeUri("040 1234567", null))
    }

    @Test
    fun waMeLinkIsNotMadeForServiceCodes() {
        assertEquals(null, waMeUri("116117", "fi"))
    }

    @Test
    fun sourcePackageIsPreferredWhenInstalled() {
        assertEquals(
            "com.whatsapp.w4b",
            preferredWhatsAppPackage("com.whatsapp.w4b") { it == "com.whatsapp.w4b" },
        )
    }

    @Test
    fun anUninstalledSourcePackageFallsBackToTheInstalledVariant() {
        assertEquals(
            "com.whatsapp",
            preferredWhatsAppPackage("com.whatsapp.w4b") { it == "com.whatsapp" },
        )
    }

    @Test
    fun withoutASourcePackageThePersonalVariantWinsOverBusiness() {
        assertEquals("com.whatsapp", preferredWhatsAppPackage(null) { true })
        assertEquals("com.whatsapp.w4b", preferredWhatsAppPackage(null) { it == "com.whatsapp.w4b" })
    }

    @Test
    fun noInstalledVariantMeansNoPackage() {
        assertEquals(null, preferredWhatsAppPackage("com.whatsapp") { false })
    }

    @Test
    fun chatLinksArePackageScopedAndPreferRegularTelegram() {
        val links = chatLinks("040 1234567", "fi") { true }
        assertEquals(
            listOf("com.whatsapp", "com.whatsapp.w4b", "org.thoughtcrime.securesms", "org.telegram.messenger"),
            links.map { it.packageName },
        )
        assertEquals(
            listOf(
                "https://wa.me/358401234567", "https://wa.me/358401234567",
                "https://signal.me/#p/+358401234567", "tg://resolve?phone=358401234567",
            ),
            links.map { it.intent().dataString },
        )
        for (link in links) {
            assertEquals(Intent.ACTION_VIEW, link.intent().action)
            assertEquals(link.packageName, link.intent().`package`)
        }
        val web = chatLinks("+358401234567", null) { it.`package` == "org.telegram.messenger.web" }
        assertEquals("org.telegram.messenger.web", web.single().packageName)
        assertTrue(chatLinks("00358401234567", null) { false }.isEmpty())
    }

    @Test
    fun noLinksForAmbiguousOrMalformedNumbers() {
        for (number in listOf("", "12345", "-1", "+0", "+123", "+1234567890123456", "Info00358123456",
            "+123456789;5", "00+358401234567", "0AB401234567", "0401234567#")) {
            assertTrue(number, chatLinks(number, "FI") { true }.isEmpty())
        }
        assertTrue(chatLinks("0401234567", "SE") { true }.isEmpty())
        assertTrue(chatLinks("0401234567", null) { true }.isEmpty())
    }

    @Test
    fun onlyMatchingVoiceActionsDuplicateTheCallback() {
        val voice = ContactAppAction(1, voipCallMime("com.whatsapp"), "call", whatsAppNumber = "358401234567")
        val business = voice.copy(mimeType = voipCallMime("com.whatsapp.w4b"))
        val other = voice.copy(whatsAppNumber = "358401234568")
        val video = voice.copy(mimeType = "vnd.android.cursor.item/vnd.com.whatsapp.video.call")
        val chat = voice.copy(mimeType = "vnd.android.cursor.item/vnd.com.whatsapp.profile")
        val actions = listOf(voice, business, other, video, chat)
        assertEquals(listOf(other, video, chat), detailAppActions(actions, "0401234567", true))
        assertEquals(actions, detailAppActions(actions, "0401234567", false))
        assertEquals(actions, detailAppActions(actions, "+46401234567", true))
        assertEquals(listOf(other, video, chat), detailAppActions(actions, "00358 40 1234567", true))
    }
}
