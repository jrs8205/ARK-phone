package org.jarsi.arkphone.data

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog.Calls
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.model.ARK_PHONE_ACCOUNT_ID
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.android.controller.ContentProviderController
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SystemCallLogRepositoryTest {
    @Test
    fun repeatQueryPreservesCallSourcesAndTheArkMarker() = runTest {
        ContentProviderController.of(CallLogProvider()).create(Calls.CONTENT_URI.authority)
        val repository = SystemCallLogRepository(
            ApplicationProvider.getApplicationContext<Application>(),
            FakePermissionChecker().apply { grant(Manifest.permission.READ_CALL_LOG) },
            StandardTestDispatcher(testScheduler),
        )
        val rows = repository.callsSince(1_000)
        assertEquals(
            listOf(CallSource.PHONE, CallSource.WHATSAPP, CallSource.WHATSAPP, CallSource.OTHER, CallSource.PHONE),
            rows.map { it.source },
        )
        assertEquals(listOf(5L), rows.filter { it.viaArkCall }.map { it.id })
    }

    private class CallLogProvider : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?) = error("Unexpected insert")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = error("Unexpected delete")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) =
            error("Unexpected update")

        override fun query(
            uri: Uri,
            projection: Array<String>?,
            selection: String?,
            selectionArgs: Array<String>?,
            sortOrder: String?,
        ): MatrixCursor {
            val columns = requireNotNull(projection)
            val cursor = MatrixCursor(columns)
            fun row(id: Long, component: String?, account: String? = null) {
                cursor.addRow(columns.map {
                    when (it) {
                        Calls._ID -> id
                        Calls.NUMBER -> "0401234567"
                        Calls.TYPE -> Calls.MISSED_TYPE
                        Calls.DATE -> 1_000L
                        Calls.PHONE_ACCOUNT_COMPONENT_NAME -> component
                        Calls.PHONE_ACCOUNT_ID -> account
                        else -> null
                    }
                })
            }
            row(1, "com.android.phone/TelephonyConnectionService", "sim-1")
            row(2, "com.whatsapp/CallConnectionService")
            row(3, "com.whatsapp.w4b/CallConnectionService")
            row(4, "org.example/CallService")
            row(5, null, ARK_PHONE_ACCOUNT_ID)
            return cursor
        }
    }
}
