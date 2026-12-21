package org.jarsi.arkphone.data

import android.telephony.PhoneNumberUtils
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.jarsi.arkphone.data.model.CallLogEntry
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.data.model.CallType
import org.jarsi.arkphone.data.model.WhatsAppCallRecord
import org.jarsi.arkphone.util.whatsAppNumberFromName
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomWhatsAppCallLogRepository @Inject constructor(
    private val dao: WhatsAppCallDao,
    private val lock: TableWriteLock,
) : WhatsAppCallLogRepository {

    override fun calls(): Flow<List<CallLogEntry>> =
        dao.calls().map { entities -> entities.map { it.toEntry() } }

    override suspend fun record(call: WhatsAppCallRecord) = lock.withLock {
        dao.insert(
            WhatsAppCallEntity(
                callerName = call.callerName,
                callerNumber = call.callerNumber,
                type = call.type.name,
                timestampMillis = call.timestampMillis,
                durationSeconds = call.durationSeconds,
                isVideo = call.isVideo,
                sourcePackage = call.sourcePackage,
            ),
        )
    }

    override suspend fun deleteCallsFor(number: String) = lock.withLock {
        val ids = dao.callsOnce()
            .filter { row -> row.effectiveNumber()?.let { PhoneNumberUtils.compare(it, number) } == true }
            .map { it.id }
        if (ids.isNotEmpty()) dao.deleteByIds(ids)
    }

    override suspend fun deleteCallsForName(name: String) = lock.withLock {
        val ids = dao.callsOnce()
            .filter { it.callerName == name && it.effectiveNumber() == null }
            .map { it.id }
        if (ids.isNotEmpty()) dao.deleteByIds(ids)
    }

    // Older versions saved some numbers in the name column. Treat them the
    // same on read and deletion, without changing stored or backed-up rows.
    private fun WhatsAppCallEntity.effectiveNumber(): String? =
        callerNumber?.takeIf { it.isNotBlank() } ?: whatsAppNumberFromName(callerName)

    private fun WhatsAppCallEntity.toEntry(): CallLogEntry {
        val number = effectiveNumber()
        return CallLogEntry(
            id = id,
            number = number.orEmpty(),
            displayName = if (callerNumber.isNullOrBlank() && number != null) null else callerName,
            type = runCatching { CallType.valueOf(type) }.getOrDefault(CallType.OTHER),
            timestampMillis = timestampMillis,
            durationSeconds = durationSeconds,
            source = CallSource.WHATSAPP,
            whatsAppPackage = sourcePackage,
        )
    }
}
