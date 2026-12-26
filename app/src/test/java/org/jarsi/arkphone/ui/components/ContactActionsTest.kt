package org.jarsi.arkphone.ui.components

import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.ContextWrapper
import android.content.Intent
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Intents.Insert
import androidx.test.core.app.ApplicationProvider
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.SearchEngine
import org.jarsi.arkphone.data.model.ContactAppAction
import org.jarsi.arkphone.util.isContactNumber
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
class ContactActionsTest {
    @Test
    fun acceptsFormattedNumbersButRejectsPlaceholdersCodesAndSenderIds() {
        for (number in listOf("+358 (40) 123-4567", "0401234567", "00358401234567", "12345")) {
            assertTrue(number, isContactNumber(number))
        }
        for (bad in listOf(null, " ", "-1", "-2", "-3", "INFO", "INFO123", "#31#0401234567", "+", "12+3", "123;456")) {
            assertFalse(bad, isContactNumber(bad))
        }
    }

    @Test
    fun addLetsUserChooseAndFallsBackOnlyIfUnavailable() {
        val attempts = mutableListOf<Intent>()
        assertTrue(launchContactEditor("0401234567", null, null) {
            attempts.add(it)
            if (attempts.size == 1) throw ActivityNotFoundException()
        })
        assertEquals(listOf(Intent.ACTION_INSERT_OR_EDIT, Intent.ACTION_INSERT), attempts.map { it.action })
        assertEquals(listOf(Contacts.CONTENT_ITEM_TYPE, Contacts.CONTENT_TYPE), attempts.map { it.type })
        for (intent in attempts) {
            assertNull(intent.data)
            assertEquals("0401234567", intent.getStringExtra(Insert.PHONE))
            assertFalse(intent.hasExtra(Insert.NAME))
        }
        assertFalse(launchContactEditor("12345", null, null) { throw ActivityNotFoundException() })
        assertFalse(launchContactEditor("12345", 2, null) { throw SecurityException() })
    }

    @Test
    fun editUsesLookupWhenAvailableAndNeverFallsThroughToInsert() {
        val attempts = mutableListOf<Intent>()
        for (key in listOf("key", null)) {
            assertFalse(launchContactEditor("0401234567", 9, key) {
                attempts.add(it)
                throw ActivityNotFoundException()
            })
        }
        assertEquals(2, attempts.size)
        assertEquals(Contacts.getLookupUri(9, "key"), attempts[0].data)
        assertEquals(ContentUris.withAppendedId(Contacts.CONTENT_URI, 9), attempts[1].data)
        attempts.forEach {
            assertEquals(Intent.ACTION_EDIT, it.action)
            assertEquals(Contacts.CONTENT_ITEM_TYPE, it.type)
            assertTrue(it.getBooleanExtra("finishActivityOnSaveCompleted", false))
        }
    }

    @Test
    fun appActionUsesThePublishedDataRowAndMime() {
        val action = ContactAppAction(123, "vnd.android.cursor.item/vnd.foo", "Message")
        val intent = contactActionIntent(action)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(ContentUris.withAppendedId(Data.CONTENT_URI, 123), intent.data)
        assertEquals(action.mimeType, intent.type)
    }

    @Test
    fun missingEditorsReportTheFailureToTheUser() {
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
            override fun startActivity(intent: Intent) {
                throw ActivityNotFoundException()
            }
        }
        context.openContactEditor("0401234567", null, null)
        assertEquals(context.getString(R.string.action_unavailable), ShadowToast.getTextOfLatestToast())
    }

    @Test fun bothSearchUrlsUseOneEncodedNumberAndTheResolvedPackage() {
        val number = "+358 (40) 123-4567"
        for ((engine, base) in listOf(SearchEngine.GOOGLE to "https://www.google.com/search",
            SearchEngine.DUCKDUCKGO to "https://duckduckgo.com/")) {
            val intent = webSearchIntent(number, engine, "org.example.browser")
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("org.example.browser", intent.`package`)
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertEquals("$base?q=%2B358%20(40)%20123-4567", intent.dataString)
            assertEquals(number, intent.data!!.getQueryParameter("q"))
        }
    }

    @Test fun aGenericBrowserWinsOverAHandlerForTheSearchDomain() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://browser.invalid/"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        fun handler(pkg: String) = android.content.pm.ResolveInfo().apply {
            isDefault = true
            activityInfo = android.content.pm.ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.Open"
                applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = pkg }
            }
        }
        val shadow = org.robolectric.Shadows.shadowOf(pm)
        shadow.addResolveInfoForIntent(probe, handler("org.example.browser"))
        shadow.addResolveInfoForIntent(webSearchIntent("123", SearchEngine.GOOGLE, null), handler("org.search"))
        assertEquals("org.example.browser", pm.defaultBrowser())
        shadow.setResolveInfosForIntent(probe, listOf(handler("android")))
        assertNull(pm.defaultBrowser())
    }

    @Test fun eachTranslationNamesTheEngineAndTheNumber() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        for (locale in listOf("en", "fi", "sv", "fr", "it", "es", "de", "pl", "pt", "et", "ru")) {
            val config = android.content.res.Configuration(context.resources.configuration)
            config.setLocale(java.util.Locale.forLanguageTag(locale))
            val local = context.createConfigurationContext(config)
            for (engine in SearchEngine.entries) {
                val text = local.getString(R.string.search_number_question, "+358 40", engine.label)
                assertTrue(locale, text.contains("+358 40") && text.contains(engine.label))
            }
        }
    }

    @Test fun missingBrowserShowsTheExistingErrorOnce() {
        var attempts = 0
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
            override fun startActivity(intent: Intent) {
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals("https://www.google.com/search?q=0401234567", intent.dataString)
                assertNull(intent.`package`)
                assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
                attempts++
                throw ActivityNotFoundException()
            }
        }
        context.searchWeb("0401234567")
        assertEquals(1, attempts)
        assertEquals(context.getString(R.string.action_unavailable), ShadowToast.getTextOfLatestToast())
    }
}
