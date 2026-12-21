package org.jarsi.arkphone.data

import androidx.room.*
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

class AddressListConverter {
    @TypeConverter
    fun encode(values: List<String>) = JsonArray(values.map(::JsonPrimitive)).toString()

    @TypeConverter
    fun decode(value: String) = Json.parseToJsonElement(value).jsonArray.map { it.jsonPrimitive.content }
}

@Entity(tableName = "message_drafts")
@TypeConverters(AddressListConverter::class)
data class MessageDraft(
    @PrimaryKey val key: String,
    val addresses: List<String>,
    val body: String,
    val updatedAt: Long,
    val token: String = UUID.randomUUID().toString(),
)

enum class ScheduleState { PENDING, CLAIMED, SUBMITTED, FAILED, OVERDUE, UNKNOWN, RESTORED }

@Entity(tableName = "scheduled_messages", indices = [Index("key"), Index("state", "dueAt")])
data class ScheduledSms(
    val key: String,
    val address: String,
    val body: String,
    val dueAt: Long,
    val subscriptionId: Int,
    val installation: String,
    val updatedAt: Long,
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val revision: Long = 1,
    val state: ScheduleState = ScheduleState.PENDING,
    val providerId: Long? = null,
    val remainingParts: String = "",
) {
    val busy: Boolean get() = state == ScheduleState.CLAIMED || state == ScheduleState.SUBMITTED
}

@Dao
interface LocalMessageDao {
    @Query("SELECT * FROM message_drafts")
    fun drafts(): Flow<List<MessageDraft>>

    @Query("SELECT * FROM message_drafts WHERE `key` = :key")
    suspend fun draft(key: String): MessageDraft?

    @Upsert
    suspend fun save(draft: MessageDraft)

    @Query("DELETE FROM message_drafts WHERE `key` = :key")
    suspend fun clearDraft(key: String)

    @Query("SELECT * FROM scheduled_messages ORDER BY dueAt, id")
    fun schedules(): Flow<List<ScheduledSms>>

    @Query("SELECT * FROM scheduled_messages WHERE `key` = :key ORDER BY dueAt, id")
    fun schedulesFor(key: String): Flow<List<ScheduledSms>>

    @Query("SELECT * FROM scheduled_messages WHERE id = :id")
    suspend fun get(id: String): ScheduledSms?

    @Insert
    suspend fun insert(sms: ScheduledSms)

    @Update
    suspend fun update(sms: ScheduledSms): Int

    @Query("""UPDATE scheduled_messages SET state = 'CLAIMED', updatedAt = :now,
        revision = revision + 1, providerId = NULL, remainingParts = ''
        WHERE id = :id AND revision = :revision AND state = :expected
        AND state NOT IN ('CLAIMED','SUBMITTED')""")
    suspend fun claim(id: String, revision: Long, expected: ScheduleState, now: Long): Int

    @Query("DELETE FROM scheduled_messages WHERE id = :id AND revision = :revision")
    suspend fun remove(id: String, revision: Long): Int
}
