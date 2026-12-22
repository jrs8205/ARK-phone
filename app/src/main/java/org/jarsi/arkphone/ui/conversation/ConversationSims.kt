package org.jarsi.arkphone.ui.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jarsi.arkphone.data.SimRepository
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.messaging.defaultMessagingSubscriptionId
import org.jarsi.arkphone.messaging.scheduleSim

internal fun initialSim(active: List<SimCard>, latest: Int?, default: Int): Int? =
    latest?.takeIf { id -> active.any { it.subscriptionId == id } } ?: scheduleSim(active, default)

/** Owned by one conversation. A removed selection must not silently become the system default. */
internal class ConversationSims(
    private val repository: SimRepository,
    private val io: CoroutineDispatcher,
) {
    private val lock = Mutex()
    private var preferred by mutableStateOf<Int?>(null)
    private var initialized = false
    var cards by mutableStateOf(emptyList<SimCard>())
        private set
    val selected: Int? get() = resolve(preferred)
    var prompt by mutableStateOf<((Int) -> Unit)?>(null)

    fun choose(id: Int) {
        preferred = id
        initialized = true
    }

    fun resolve(id: Int?): Int? = cards.singleOrNull()?.subscriptionId
        ?: id?.takeIf { requested -> cards.any { it.subscriptionId == requested } }

    suspend fun refresh(latest: Int?) = lock.withLock {
        val active = repository.activeSims().filter { it.subscriptionId >= 0 }
        val default = if (!initialized && active.size > 1) withContext(io) { defaultMessagingSubscriptionId() } else -1
        if (!initialized && active.isNotEmpty()) {
            preferred = initialSim(active, latest, default)
            initialized = true
        }
        cards = active
    }
}
