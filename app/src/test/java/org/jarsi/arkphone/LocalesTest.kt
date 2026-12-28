package org.jarsi.arkphone

import android.app.Application
import android.content.res.Configuration
import android.util.Xml
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.util.Locale

/**
 * Every language the app ships is both declared for the Android 13 per-app
 * language picker and actually translated; anything else falls back to English.
 */
@RunWith(RobolectricTestRunner::class)
class LocalesTest {

    private val supported = listOf("en", "fi", "sv", "de", "fr", "es", "et", "ru", "pt", "it", "pl")

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun stringIn(languageTag: String, id: Int, vararg formatArgs: Any): String {
        val config = Configuration(context.resources.configuration)
        config.setLocale(Locale.forLanguageTag(languageTag))
        return context.createConfigurationContext(config).getString(id, *formatArgs)
    }

    @Test
    fun `locale config lists exactly the supported languages`() {
        val parser = context.resources.getXml(R.xml.locales_config)
        val declared = mutableListOf<String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "locale") {
                declared += parser.getAttributeValue("http://schemas.android.com/apk/res/android", "name")
            }
        }
        assertEquals(supported, declared)
    }

    @Test
    fun `every supported language has its own translation`() {
        val english = stringIn("en", R.string.recents_empty)
        for (tag in supported.filter { it != "en" }) {
            assertNotEquals("$tag still shows English", english, stringIn(tag, R.string.recents_empty))
        }
    }

    @Test
    fun `an unsupported language falls back to English`() {
        assertEquals(stringIn("en", R.string.recents_empty), stringIn("ja", R.string.recents_empty))
    }

    /** Every surface a hidden or unknown caller reaches: the spoken
     *  announcement, the in-call screen, the notification and the log. */
    private val unknownCallerStrings = mapOf(
        "announce_unknown_caller" to R.string.announce_unknown_caller,
        "announce_whatsapp_unknown_caller" to R.string.announce_whatsapp_unknown_caller,
        "incall_unknown_number" to R.string.incall_unknown_number,
        "incall_unknown_caller" to R.string.incall_unknown_caller,
        "call_log_unknown_caller" to R.string.call_log_unknown_caller,
    )

    @Test
    fun `an unknown caller is named in every supported language`() {
        for ((name, id) in unknownCallerStrings) {
            val english = stringIn("en", id)
            assertTrue("$name is blank in English", english.isNotBlank())
            for (tag in supported.filter { it != "en" }) {
                val translated = stringIn(tag, id)
                assertTrue("$name is blank in $tag", translated.isNotBlank())
                assertNotEquals("$name still shows English in $tag", english, translated)
            }
        }
    }

    @Test
    fun `a named caller is announced in every supported language`() {
        val english = stringIn("en", R.string.announce_caller, "Jarsi")
        assertTrue(english.contains("Jarsi"))
        for (tag in supported.filter { it != "en" }) {
            val translated = stringIn(tag, R.string.announce_caller, "Jarsi")
            assertTrue("announce_caller drops the name in $tag", translated.contains("Jarsi"))
            assertNotEquals("announce_caller still shows English in $tag", english, translated)
        }
    }

    @Test
    fun `return to call includes the caller in every language`() {
        val english = stringIn("en", R.string.return_to_call, "Ada")
        for (tag in supported) {
            val label = stringIn(tag, R.string.return_to_call, "Ada")
            assertTrue("caller missing in $tag", label.contains("Ada"))
            if (tag != "en") assertNotEquals("English fallback in $tag", english, label)
        }
    }

    @Test
    fun `the Finnish announcements read as the family hears them`() {
        assertEquals("Tuntematon soittaja soittaa", stringIn("fi", R.string.announce_unknown_caller))
        assertEquals("Jarsi soittaa", stringIn("fi", R.string.announce_caller, "Jarsi"))
    }

    @Test
    fun searchContactActionsAndImageCommandsAreTranslated() {
        val labels = listOf(
            R.string.recents_search_hint, R.string.search_no_results, R.string.add_to_contacts,
            R.string.action_unavailable, R.string.open_chat_in, R.string.open_picture,
        )
        for (id in labels) {
            val english = stringIn("en", id, 2)
            for (tag in supported.filter { it != "en" }) {
                val value = stringIn(tag, id, 2)
                assertTrue("$tag blank for $english", value.isNotBlank())
                assertNotEquals("$tag still shows $english", english, value)
            }
        }
    }

    @Test
    fun backupLookMessagesAreLocalizedAndFormatBothCounts() {
        for (tag in supported) {
            val label = stringIn(tag, R.string.backup_looks_preview, 17, 26)
            assertTrue(tag, label.contains("17") && label.contains("26"))
            assertTrue(tag, stringIn(tag, R.string.backup_looks_omitted, 41).contains("41"))
            if (tag != "en") {
                assertNotEquals(tag, stringIn("en", R.string.backup_looks_preview, 17, 26), label)
                assertNotEquals(tag, stringIn("en", R.string.backup_looks_omitted, 41),
                    stringIn(tag, R.string.backup_looks_omitted, 41))
                assertNotEquals(tag, stringIn("en", R.string.backup_error_too_large),
                    stringIn(tag, R.string.backup_error_too_large))
            }
        }
        val warning = stringIn("fi", R.string.backup_unencrypted_warning)
        assertTrue(warning.contains("kuvat") && warning.contains("puhelinnumerot"))
    }

    @Test
    fun incomingArkCallNamesTheRouteInEveryLanguage() {
        val label = R.string.notification_incoming_ark_title
        val english = stringIn("en", label)
        assertEquals("Incoming ARK call", english)
        assertEquals("Saapuva ARK-puhelu", stringIn("fi", label))
        for (tag in supported) {
            val text = stringIn(tag, label)
            assertTrue(tag, text.contains("ARK"))
            assertNotEquals(tag, stringIn(tag, R.string.notification_incoming_title), text)
            assertNotEquals(tag, stringIn(tag, R.string.incall_ark_call), text)
            if (tag != "en") assertNotEquals(tag, english, text)
        }
    }

    @Test
    fun arkCallLabelsAndFallbackDescriptionsAreLocalized() {
        assertEquals("ARK call", stringIn("en", R.string.incall_ark_call))
        assertEquals("ARK-puhelu", stringIn("fi", R.string.incall_ark_call))
        for (tag in supported) {
            for (id in listOf(R.string.incall_ark_call, R.string.ark_call_description)) {
                val value = stringIn(tag, id)
                assertTrue(tag, value.contains("ARK"))
                if (tag != "en") assertNotEquals(tag, stringIn("en", id), value)
            }
        }
    }

    @Test
    fun arkCallDescriptionContainsTheVisibleLabelInEveryLanguage() {
        val missing = supported.filterNot { tag ->
            stringIn(tag, R.string.ark_call_description).contains(stringIn(tag, R.string.incall_ark_call))
        }
        assertTrue("ARK call label missing in $missing", missing.isEmpty())
    }

    @Test
    fun showContactHasItsOwnLabelInEveryLanguage() {
        val english = stringIn("en", R.string.show_contact)
        assertEquals("Show contact", english)
        assertEquals("Näytä yhteystieto", stringIn("fi", R.string.show_contact))
        for (tag in supported) {
            val label = stringIn(tag, R.string.show_contact)
            assertTrue("$tag missing Show contact", label.isNotBlank())
            if (tag != "en") assertNotEquals("$tag uses English", english, label)
            assertNotEquals("$tag duplicates Edit", stringIn(tag, R.string.contact_card_edit), label)
        }
    }

    @Test
    fun everyLanguageDeclaresAllTranslatableStringKeys() {
        // Read declarations directly so Android's English fallback cannot mask a missing key.
        fun keys(tag: String): Set<String> {
            val suffix = if (tag == "en") "" else "-$tag"
            return File("src/main/res/values$suffix/strings.xml").reader().use { reader ->
                val parser = Xml.newPullParser()
                parser.setInput(reader)
                buildSet {
                    while (parser.next() != XmlPullParser.END_DOCUMENT) {
                        if (parser.eventType == XmlPullParser.START_TAG && parser.name in setOf("string", "plurals") &&
                            parser.getAttributeValue(null, "translatable") != "false"
                        ) add(parser.name + "/" + parser.getAttributeValue(null, "name"))
                    }
                }
            }
        }
        val english = keys("en")
        assertTrue("string/draft_error" in english)
        assertTrue("string/message_templates" in english)
        assertTrue("string/template_replace" in english)
        assertTrue("string/template_text" in english)
        assertTrue("string/dialpad_sms" in english)
        assertTrue("plurals/sms_parts" in english)
        for (tag in supported.filter { it != "en" }) assertEquals(tag, english, keys(tag))
    }

    @Test
    fun draftAndSchedulingLabelsAreLocalized() {
        val labels = listOf(
            R.string.draft_label,
            R.string.draft_conflict,
            R.string.draft_keep,
            R.string.draft_shared,
            R.string.draft_unsent,
            R.string.schedule_message,
            R.string.schedule_only_text,
            R.string.schedule_access,
            R.string.schedule_open,
            R.string.schedule_time,
            R.string.schedule_past,
            R.string.schedule_sends,
            R.string.schedule_now,
            R.string.schedule_edit,
            R.string.schedule_cancel,
            R.string.schedule_not_sent,
            R.string.schedule_unknown,
            R.string.schedule_again,
            R.string.schedule_restore,
            R.string.schedule_delete_warning,
            R.string.schedule_sim,
            R.string.schedule_clock,
            R.string.schedule_error,
            R.string.draft_error,
            R.string.schedule_confirm,
        )
        for (id in labels) {
            val english = stringIn("en", id, "08:00")
            for (tag in supported.filter { it != "en" }) {
                val value = stringIn(tag, id, "08:00")
                assertTrue(value.isNotBlank())
                assertNotEquals("English fallback for $tag", english, value)
                if (id == R.string.schedule_sends) assertTrue(value.contains("08:00"))
            }
        }
    }
}
