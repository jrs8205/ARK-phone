package org.jarsi.arkphone.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.backup.BackupStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageMigrationTest {
    @Test
    fun diskUpgradePreservesCallsAndLinksAndNewRowsSurviveReopen() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val name = "messages-upgrade.db"
        app.deleteDatabase(name)
        app.openOrCreateDatabase(name, 0, null).use {
            it.execSQL("""CREATE TABLE whatsapp_calls (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                callerName TEXT, callerNumber TEXT, type TEXT NOT NULL, timestampMillis INTEGER NOT NULL,
                durationSeconds INTEGER NOT NULL, isVideo INTEGER NOT NULL,
                sourcePackage TEXT NOT NULL DEFAULT 'com.whatsapp')""")
            it.execSQL("""CREATE TABLE ark_links (numberKey TEXT NOT NULL PRIMARY KEY, number TEXT NOT NULL,
                code TEXT NOT NULL, nickname TEXT NOT NULL, publicKey TEXT NOT NULL, linkedAtMillis INTEGER NOT NULL)""")
            it.execSQL("INSERT INTO whatsapp_calls VALUES (1,'Ada','123','INCOMING',1,5,0,'com.whatsapp')")
            it.execSQL("INSERT INTO ark_links VALUES ('123','123','code','Ada','pk',1)")
            it.version = 3
        }
        fun open() = Room.databaseBuilder(app, ArkPhoneDatabase::class.java, name)
            .addMigrations(*ArkPhoneDatabase.MIGRATIONS).allowMainThreadQueries().build()
        suspend fun withDb(block: suspend (ArkPhoneDatabase) -> Unit) {
            val database = open()
            try { block(database) } finally { database.close() }
        }
        val draft = MessageDraft("123", listOf("123"), " . ", 99)
        val sms = ScheduledSms(key = "123", address = "123", body = ".", dueAt = 999,
            subscriptionId = 3, installation = "local", updatedAt = 1)
        try {
            withDb { db ->
                assertEquals("Ada", db.whatsAppCallDao().callsOnce().single().callerName)
                assertEquals("Ada", db.arkLinkDao().all().single().nickname)
                val dao = db.localMessages()
                assertTrue(dao.drafts().first().isEmpty())
                assertTrue(dao.schedules().first().isEmpty())
                dao.save(draft)
                dao.insert(sms)
                val tables = db.openHelper.readableDatabase.query(
                    "SELECT name FROM sqlite_master WHERE type='table'",
                ).use { cursor ->
                    buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
                } - setOf("sqlite_sequence", "android_metadata", "room_master_table")
                assertEquals(BackupStore.EXPORTED_TABLES + BackupStore.LOCAL_TABLES, tables)
                assertTrue(BackupStore.EXPORTED_TABLES.intersect(BackupStore.LOCAL_TABLES).isEmpty())
            }
            withDb { db ->
                assertEquals(draft, db.localMessages().draft(draft.key))
                assertEquals(sms, db.localMessages().get(sms.id))
            }
        } finally {
            app.deleteDatabase(name)
        }
    }
}
