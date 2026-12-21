package org.jarsi.arkphone.messaging

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.data.MessageOutbox
import org.jarsi.arkphone.data.ScheduleState
import org.jarsi.arkphone.data.ScheduleState.*
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.util.isContactNumber

fun scheduleSim(active: List<SimCard>, default: Int): Int? =
    active.singleOrNull()?.subscriptionId ?: default.takeIf { id -> active.any { it.subscriptionId == id } }

enum class ProviderResult { SENT, FAILED, REMOVE }

interface ScheduleDevice {
    fun installation(): String
    fun exactAllowed(): Boolean
    suspend fun canSend(subscriptionId: Int): Boolean
    fun arm(row: ScheduledSms, at: Long)
    fun disarm(row: ScheduledSms)
    fun notifyUser(row: ScheduledSms)
    fun dismiss(row: ScheduledSms)
    fun interruptedProviderId(row: ScheduledSms): Long?
    fun provider(row: ScheduledSms, result: ProviderResult)
}

@Singleton
class ScheduleEngine @Inject constructor(
    private val store: MessageOutbox,
    private val sender: SmsSender,
    private val device: ScheduleDevice,
) {
    private val dao = store.dao
    private val clock = store.clock

    private suspend fun <T> serialized(action: suspend () -> T) =
        withContext(store.io) { store.locked(action) }

    /** Arm inside the transaction. A refused alarm rolls back both the edit and draft removal.
     * Alarm intents only wake reconciliation, so even an orphan wake cannot send stale content. */
    suspend fun save(
        input: ScheduledSms,
        old: ScheduledSms?,
        consumeDraft: (suspend () -> Boolean)? = null,
    ): Boolean = serialized {
        if (!device.exactAllowed() || input.body.isBlank() || !isContactNumber(input.address) ||
            !device.canSend(input.subscriptionId) || input.dueAt <= clock.nowMillis()
        ) return@serialized false
        if (old != null && (old.busy || old.id != input.id || dao.get(old.id) != old)) return@serialized false
        val row = input.copy(
            state = PENDING, revision = (old?.revision ?: 0) + 1, installation = device.installation(),
            updatedAt = clock.nowMillis(), providerId = null, remainingParts = "",
        )
        try {
            store.database.withTransaction {
                if (consumeDraft != null) {
                    check(consumeDraft())
                    dao.clearDraft(row.key)
                }
                if (old == null) dao.insert(row) else check(dao.update(row) == 1)
                device.arm(row, row.dueAt)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return@serialized false
        }
        if (consumeDraft != null) store.cleared(row.key)
        old?.let { retire(it) }
        true
    }

    private fun retire(row: ScheduledSms, result: ProviderResult = ProviderResult.REMOVE) {
        device.disarm(row)
        device.dismiss(row)
        if (row.providerId != null) device.provider(row, result)
    }

    suspend fun cancel(id: String, revision: Long) = serialized {
        val row = dao.get(id) ?: return@serialized
        if (row.revision != revision || row.busy || dao.remove(id, revision) != 1) return@serialized
        // Cancel stops local actions. An uncertain handoff may already have reached the radio.
        retire(row, if (row.state == UNKNOWN) ProviderResult.FAILED else ProviderResult.REMOVE)
    }

    suspend fun delete(key: String, deleteThread: suspend () -> Boolean): Boolean = serialized {
        val rows = dao.schedulesFor(key).first()
        if (!deleteThread()) return@serialized false
        store.database.withTransaction {
            dao.clearDraft(key)
            rows.forEach { dao.remove(it.id, it.revision) }
        }
        store.cleared(key)
        rows.forEach { retire(it) }
        true
    }

    suspend fun reconcile() = serialized {
        val rows = dao.schedules().first()
        if (rows.isEmpty()) return@serialized
        val here = device.installation()
        for (row in rows) {
            val now = clock.nowMillis()
            when {
                row.installation != here -> if (row.state != RESTORED) {
                    // A provider id or SIM from a different phone has no authority here.
                    stop(row.copy(providerId = null, remainingParts = ""), RESTORED)
                }
                row.state == CLAIMED -> stop(linkInterrupted(row), UNKNOWN)
                row.state == SUBMITTED -> {
                    val deadline = row.updatedAt + REPORT_TIMEOUT
                    if (now >= deadline) stop(row, UNKNOWN)
                    else if (device.exactAllowed()) runCatching { device.arm(row, deadline) }
                }
                row.state != PENDING -> Unit
                now - row.dueAt > GRACE -> stop(row, OVERDUE)
                now >= row.dueAt -> dispatch(row)
                !device.exactAllowed() -> Unit // Only future wakes need access. The bubble explains it.
                else -> try {
                    device.arm(row, row.dueAt)
                } catch (_: RuntimeException) {
                    stop(row, FAILED)
                }
            }
        }
    }

    suspend fun sendNow(id: String, revision: Long, confirmedSim: Int? = null) = serialized {
        val row = dao.get(id) ?: return@serialized
        if (row.busy || row.revision != revision) return@serialized
        if (row.installation != device.installation() || row.state == RESTORED) {
            if (confirmedSim == null) return@serialized
            val confirmed = row.copy(
                installation = device.installation(), subscriptionId = confirmedSim,
                providerId = null, remainingParts = "", state = FAILED, revision = revision + 1,
            )
            dao.update(confirmed)
            dispatch(confirmed)
        } else {
            dispatch(row)
        }
    }

    private suspend fun dispatch(row: ScheduledSms) {
        if (row.subscriptionId < 0 || !isContactNumber(row.address) || !device.canSend(row.subscriptionId)) {
            if (row.state == UNKNOWN) device.notifyUser(row) else stop(row, FAILED)
            return
        }
        // Persist ownership BEFORE any provider or radio side effect. Never requeue a claim.
        if (dao.claim(row.id, row.revision, row.state, clock.nowMillis()) != 1) return
        val claimed = checkNotNull(dao.get(row.id))
        retire(row)
        var attempt = claimed
        try {
            sender.sendScheduled(claimed) { providerId, count ->
                check(count > 0)
                attempt = claimed.copy(
                    providerId = providerId, state = SUBMITTED,
                    remainingParts = (0 until count).joinToString(","),
                )
                check(dao.update(attempt) == 1)
                if (device.exactAllowed()) runCatching { device.arm(attempt, attempt.updatedAt + REPORT_TIMEOUT) }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (attempt.providerId == null) stop(linkInterrupted(attempt), FAILED)
            else stop(attempt, UNKNOWN)
        }
    }

    private suspend fun linkInterrupted(row: ScheduledSms): ScheduledSms {
        if (row.providerId != null) return row
        val id = device.interruptedProviderId(row) ?: return row
        if (dao.schedules().first().any { it.installation == row.installation && it.providerId == id }) return row
        return row.copy(providerId = id)
    }

    /** The broadcast may arrive after a timeout, after a manual resend, or twice. */
    suspend fun part(id: String, revision: Long, providerId: Long, index: Int, ok: Boolean) = serialized {
        val row = dao.get(id) ?: return@serialized
        if (row.revision != revision || row.providerId != providerId ||
            row.installation != device.installation() || row.state !in setOf(SUBMITTED, UNKNOWN)
        ) return@serialized
        val remaining = row.remainingParts.split(',').toMutableSet()
        if (!remaining.remove(index.toString())) return@serialized
        when {
            !ok -> stop(row, FAILED)
            remaining.isNotEmpty() -> dao.update(row.copy(remainingParts = remaining.joinToString(",")))
            else -> {
                device.provider(row, ProviderResult.SENT)
                dao.remove(id, revision)
                device.disarm(row)
                device.dismiss(row)
            }
        }
        Unit
    }

    private suspend fun stop(row: ScheduledSms, state: ScheduleState) {
        val stopped = row.copy(
            state = state,
            revision = if (state == UNKNOWN) row.revision else row.revision + 1,
        )
        dao.update(stopped)
        device.disarm(row)
        if (state == FAILED && row.providerId != null) device.provider(row, ProviderResult.FAILED)
        device.notifyUser(stopped)
    }

    private companion object {
        const val GRACE = 3_600_000L
        const val REPORT_TIMEOUT = 15 * 60_000L
    }
}
