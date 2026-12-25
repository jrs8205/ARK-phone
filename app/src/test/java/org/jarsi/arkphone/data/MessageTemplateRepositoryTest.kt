package org.jarsi.arkphone.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.testing.InMemoryPreferencesDataStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessageTemplateRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val store = InMemoryPreferencesDataStore()
    private val repo = MessageTemplateRepository(store)

    @Test fun orderIdsLimitsAndConcurrentChanges() = runTest {
        assertTrue(repo.templates.first().isEmpty())
        val emoji = "🚚"
        assertFalse(repo.save(null, "x", " \n "))
        assertFalse(repo.save(null, emoji.repeat(41), "ok"))
        assertFalse(repo.save(null, "", emoji.repeat(1001)))
        assertTrue(repo.save(null, emoji.repeat(40), emoji.repeat(1000)))
        val first = repo.templates.first().single()
        assertTrue(repo.save(null, "", "line 1\nline 2"))
        val second = repo.templates.first().last()
        assertEquals("line 1", second.title)
        assertTrue(repo.save(first.id, "Edited", " a\n🚚 "))
        assertEquals(listOf(first.copy(name = "Edited", text = " a\n🚚 "), second), repo.templates.first())
        repeat(47) { assertTrue(repo.save(null, "", "a")) }
        store.beforeNextUpdate = { assertTrue(repo.save(null, "", "won")) }
        assertFalse(repo.save(null, "", "lost"))
        assertEquals(50, repo.templates.first().map { it.id }.distinct().size)
        assertTrue(repo.delete(first.id))
        assertEquals(second, repo.templates.first().first())
        assertFalse(repo.save(first.id, "", "stale"))
    }

    @Test fun unreadableSettingsNeverBreakTheReader() = runTest {
        store.edit { it[intPreferencesKey("message_templates")] = 17 }
        assertTrue(repo.templates.first().isEmpty())
        for (bad in listOf("[", "{}", "null", "[42]", "[{\"id\":12,\"text\":null}]")) {
            store.edit { it[stringPreferencesKey("message_templates")] = bad }
            assertTrue(repo.templates.first().isEmpty())
        }
    }

    @Test fun reopeningTheFilePreservesTheExactTextAndId() = runBlocking {
        val file = File(folder.root, "settings.preferences_pb")
        suspend fun open(write: Boolean): MessageTemplate {
            val job = SupervisorJob()
            try {
                val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
                val repository = MessageTemplateRepository(data)
                if (write) assertTrue(repository.save(null, "Trip", " å ä ö\n🚚 & + 100% "))
                return repository.templates.first().single()
            } finally {
                job.cancelAndJoin()
            }
        }
        val original = open(true)
        assertEquals(" å ä ö\n🚚 & + 100% ", original.text)
        assertEquals(original, open(false))
    }
}
