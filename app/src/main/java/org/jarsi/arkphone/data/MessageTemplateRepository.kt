package org.jarsi.arkphone.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

data class MessageTemplate(val id: String, val name: String, val text: String) {
    val title get() = name.ifBlank { text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty() }

    companion object {
        const val MAX_COUNT = 50
        const val MAX_NAME = 40
        const val MAX_TEXT = 1000

        fun valid(name: String, text: String) =
            name.codePointCount(0, name.length) <= MAX_NAME && text.isNotBlank() &&
                text.codePointCount(0, text.length) <= MAX_TEXT

        fun checked(rows: List<MessageTemplate>) = rows.asSequence()
            .filter { it.id.isNotBlank() && it.id.length <= 64 && valid(it.name, it.text) }
            .distinctBy { it.id }.take(MAX_COUNT).toList()

        fun encode(rows: List<MessageTemplate>) = JsonArray(rows.map { row ->
            buildJsonObject {
                put("id", row.id)
                put("name", row.name)
                put("text", row.text)
            }
        })

        /** Decode each row independently so an invalid field never rejects the entire backup. */
        fun decode(array: JsonArray): List<MessageTemplate> = array.mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            fun string(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            MessageTemplate(
                string("id") ?: return@mapNotNull null,
                if ("name" in row) string("name") ?: return@mapNotNull null else "",
                string("text") ?: return@mapNotNull null,
            )
        }
    }
}

/** A separate subscription keeps template data out of Settings and its call-time cache. */
@Singleton
class MessageTemplateRepository @Inject constructor(private val data: DataStore<Preferences>) {
    val templates: Flow<List<MessageTemplate>> = data.data
        .map { raw(it) }
        .distinctUntilChanged()
        .map { decodeStored(it) }
        .catch { if (it is IOException) emit(emptyList()) else throw it }
        .flowOn(Dispatchers.Default)

    suspend fun save(id: String?, name: String, text: String): Boolean {
        if (!MessageTemplate.valid(name, text)) return false
        return update { rows ->
            if (id == null) {
                rows.size < MessageTemplate.MAX_COUNT &&
                    rows.add(MessageTemplate(UUID.randomUUID().toString(), name, text))
            } else {
                val index = rows.indexOfFirst { it.id == id }
                if (index < 0) return@update false
                rows[index] = MessageTemplate(id, name, text)
                true
            }
        }
    }

    suspend fun delete(id: String) = update { rows -> rows.removeAll { it.id == id } }

    private suspend fun update(change: (MutableList<MessageTemplate>) -> Boolean): Boolean {
        var changed = false
        data.edit { prefs ->
            val rows = read(prefs).toMutableList()
            changed = change(rows)
            if (changed) write(prefs, rows)
        }
        return changed
    }

    internal companion object {
        val key = stringPreferencesKey("message_templates")

        fun raw(prefs: Preferences): String? = prefs.asMap()[key] as? String
        fun read(prefs: Preferences) = decodeStored(raw(prefs))

        private fun decodeStored(raw: String?): List<MessageTemplate> {
            if (raw == null) return emptyList()
            return try {
                MessageTemplate.checked(MessageTemplate.decode(Json.parseToJsonElement(raw).jsonArray))
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
        }

        fun write(prefs: MutablePreferences, rows: List<MessageTemplate>) {
            prefs[key] = MessageTemplate.encode(rows).toString()
        }
    }
}
