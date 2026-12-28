package org.jarsi.arkphone.data

import android.telephony.PhoneNumberUtils
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.util.DialingRegion

/** Never equate unrelated countries by suffix, or translate a sender ID into keypad digits. */
fun recipientKey(addresses: List<String>, region: String): String {
    val canonical = addresses.map { raw ->
        val address = raw.trim()
        if (address.any(Char::isLetter) || address.any { it in "*#;,@:" }) {
            "id:" + address.lowercase(Locale.ROOT)
        } else {
            dialNumberKey(address, region).ifEmpty { "id:$address" }
        }
    }.distinct().sorted()
    return AddressListConverter().encode(canonical)
}

internal fun dialNumberKey(address: String, region: String): String {
    val compact = PhoneNumberUtils.normalizeNumber(address)
    val international = if (compact.startsWith("00")) "+" + compact.drop(2) else compact
    val e164 = if (region.isEmpty()) null else PhoneNumberUtils.formatNumberToE164(international, region)
    return e164 ?: international
}

/** After a lost SIM or a device transfer the same local spelling can resolve in a
 * different country. Only accept an unambiguous exact dial string as a fallback. */
internal class LocalRecipientKeys(
    drafts: List<MessageDraft>,
    schedules: List<ScheduledSms>,
    private val region: String,
) {
    private val byDialString = (drafts.map { it.addresses to it.key } +
        schedules.map { listOf(it.address) to it.key })
        .groupBy({ recipientKey(it.first, "") }, { it.second })
    private val known = byDialString.values.flatten().toSet()

    fun resolve(addresses: List<String>): String {
        val key = recipientKey(addresses, region)
        if (key in known || known.isEmpty()) return key
        return byDialString[recipientKey(addresses, "")]?.distinct()?.singleOrNull() ?: key
    }
}

@Singleton
class MessageOutbox @Inject constructor(
    val database: ArkPhoneDatabase,
    val region: DialingRegion,
    val clock: Clock,
    @ApplicationScope val scope: CoroutineScope,
    @IoDispatcher val io: CoroutineDispatcher,
) {
    val dao = database.localMessages()
    private val mutex = Mutex()

    // Order flush, send, schedule and deletion across activities. SQLite's conditional
    // claim is the durable authority for dispatch even when several receivers wake up.
    suspend fun <T> locked(action: suspend () -> T): T = mutex.withLock { action() }

    suspend fun resolveKey(addresses: List<String>) = withContext(io) {
        LocalRecipientKeys(dao.drafts().first(), dao.schedules().first(), region.countryIso()).resolve(addresses)
    }

    // Writes capture this at keystroke time, before debounce. Clears are serialized by the mutex.
    private val generations = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun generation(key: String) = generations[key] ?: 0L
    fun cleared(key: String) { generations[key] = generation(key) + 1 }
}
