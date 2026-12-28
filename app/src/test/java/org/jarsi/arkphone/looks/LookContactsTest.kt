package org.jarsi.arkphone.looks

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.PhoneLookup
import android.provider.ContactsContract.RawContacts
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import org.jarsi.arkphone.util.PermissionChecker
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class LookContactsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private var allowed = true
    private val permission = object : PermissionChecker {
        override fun has(permission: String) = allowed
    }
    private var matches = listOf(1L, 1L, 2L)
    private var failRaw = false
    private val provider = object : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?) = error("Unexpected write")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = error("Unexpected write")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) =
            error("Unexpected write")
        override fun query(uri: Uri, projection: Array<String>?, selection: String?,
                           selectionArgs: Array<String>?, sortOrder: String?): MatrixCursor? {
            val cursor = MatrixCursor(projection!!)
            when {
                uri.toString().startsWith(PhoneLookup.CONTENT_FILTER_URI.toString()) ->
                    matches.forEach { cursor.addRow(arrayOf(it)) }
                uri == Phone.CONTENT_URI -> cursor.addRow(arrayOf<Any>(1, "0401000002"))
                uri == RawContacts.CONTENT_URI -> {
                    if (failRaw) return null
                    cursor.addRow(arrayOf(1, 11, 0))
                    cursor.addRow(arrayOf(1, 22, 0))
                }
                uri == Contacts.CONTENT_URI -> cursor.addRow(arrayOf<Any>(1, "new.combined", "New"))
                uri == Contacts.getLookupUri(2, "old") -> cursor.addRow(arrayOf(1))
                else -> error("Unexpected query")
            }
            return cursor
        }
    }

    @Test fun allLookupRowsOldKeyResolutionAndRegionalFallback() {
        provider.attachInfo(context, null)
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, provider)
        val source = AndroidLookContacts(context.contentResolver, permission) { "FI" }
        val caller = "+358401000002"
        assertNull(source.read(caller)!!.byNumber(caller))
        matches = listOf(1, 1)
        assertEquals("New", source.read(caller)!!.byNumber(caller)!!.name)
        matches = emptyList()
        val book = source.read(caller)!!
        assertEquals(1L, book.byNumber(caller)!!.id)
        val old = LookIdentity(2, "old", listOf(33), emptyList())
        assertNull(book.resolve(old).contact)
        assertEquals(listOf(11L, 22L), book.resolve(old.copy(numbers = listOf(caller))).contact!!.rawIds)
        failRaw = true
        try { source.read(null); fail() } catch (_: IOException) {}
        allowed = false
        assertNull(source.read(null))
    }

    @Test fun oldIdStillPresentMakesANameOnlyLookupInconclusive() {
        val current = LookContact(1, "new", listOf(11), listOf("0405550002"), "Same name")
        val book = LookBook(listOf(current), "FI") { 1L }
        val old = LookIdentity(1, "old", listOf(22), listOf("+358405550001"))
        assertEquals(LookBook.Resolution(null, false), book.resolve(old))
    }
}
