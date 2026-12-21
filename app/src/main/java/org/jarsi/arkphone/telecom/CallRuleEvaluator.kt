package org.jarsi.arkphone.telecom

import android.Manifest
import kotlinx.coroutines.withTimeoutOrNull
import org.jarsi.arkphone.data.CallLogRepository
import org.jarsi.arkphone.data.ContactsRepository
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.data.model.CallSource
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.util.PermissionChecker
import org.jarsi.arkphone.util.minutesOfDay
import org.jarsi.arkphone.util.sameCaller
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Evaluates the blocking rules for one incoming call. Shared by the
 * screening service (which Android only feeds calls from non-contacts) and
 * the in-call service (which sees every call and rejects rule-blocked calls
 * from saved contacts before they ring).
 */
@Singleton
class CallRuleEvaluator @Inject constructor(
    private val settingsCache: SettingsCache,
    private val contactsRepository: ContactsRepository,
    private val callLogRepository: CallLogRepository,
    private val clock: Clock,
    private val permissionChecker: PermissionChecker,
) {
    companion object {
        private const val SETTINGS_TIMEOUT_MILLIS = 1_000L
    }

    data class Decision(val block: Boolean, val details: String)

    suspend fun evaluate(number: String?, simAccountId: String? = null): Decision {
        val settings = withTimeoutOrNull(SETTINGS_TIMEOUT_MILLIS) { settingsCache.await() }
            ?: settingsCache.current
        // Blocking one specific number mirrors the old system-wide block:
        // it applies on every SIM, so it is checked before the SIM gate.
        val explicitBlock = !number.isNullOrBlank() &&
            settings.blockedNumbers.any { sameCaller(it, number) }
        // Rules can be limited to one SIM. An unknown account still gets
        // evaluated: some devices report none, and skipping there would
        // silently turn blocking off altogether.
        val restrictedTo = settings.blockingSimAccountId
        if (restrictedTo != null && simAccountId != null && simAccountId != restrictedTo &&
            !explicitBlock
        ) {
            return Decision(block = false, details = "block=false otherSim=$simAccountId")
        }
        val now = minutesOfDay(clock.nowMillis())
        // Every ringing call runs through here inside the screening
        // deadline: when no enabled rule could block this caller, skip the
        // contact lookup and the call-log read entirely.
        val rulesCanBlock = if (number.isNullOrBlank()) {
            settings.blockHiddenNumbers || settings.blockAllCallers
        } else {
            explicitBlock || settings.blockAllCallers || settings.blockUnknownCallers ||
                settings.blockedPrefixes.isNotEmpty()
        }
        if (!rulesCanBlock) return Decision(block = false, details = "block=false noBlockingRuleEnabled")
        // Without READ_CONTACTS every caller would look unknown and the
        // unknown-caller rule would reject saved contacts too — fail open
        // and treat the caller as known instead.
        val contactsReadable = permissionChecker.has(Manifest.permission.READ_CONTACTS)
        val needsContact = !number.isNullOrBlank() && contactsReadable &&
            (settings.blockUnknownCallers || settings.alwaysAllowFavorites)
        val match = if (needsContact) contactsRepository.lookupContact(number!!) else null
        val repeat = !number.isNullOrBlank() && settings.allowRepeatCallers &&
            isRepeatCaller(number, settings.repeatCallerWindowMinutes)
        val block = shouldBlockCall(
            number = number,
            isInContacts = if (contactsReadable) match != null else true,
            isFavorite = match?.starred == true,
            isRepeatCaller = repeat,
            minutesOfDay = now,
            settings = settings,
        )
        return Decision(
            block = block,
            details = "block=$block sim=$simAccountId hidden=${number.isNullOrBlank()}" +
                " inContacts=${match != null} contactsReadable=$contactsReadable" +
                " contactLookedUp=$needsContact favorite=${match?.starred == true}" +
                " repeat=$repeat scheduleActive=${blockingScheduleActive(now, settings)}" +
                " blockAll=${settings.blockAllCallers} blockUnknown=${settings.blockUnknownCallers}",
        )
    }

    private suspend fun isRepeatCaller(number: String, windowMinutes: Int): Boolean {
        val cutoff = clock.nowMillis() - windowMinutes * 60_000L
        return runCatching {
            // WhatsApp numbers can come from display text. ARK links still count.
            callLogRepository.callsSince(cutoff).any {
                it.source != CallSource.WHATSAPP && sameCaller(it.number, number)
            }
        }.getOrDefault(false)
    }
}
