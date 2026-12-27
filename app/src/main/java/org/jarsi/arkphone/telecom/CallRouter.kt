package org.jarsi.arkphone.telecom

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.voip.ArkLink
import org.jarsi.arkphone.voip.ArkLinkCache
import org.jarsi.arkphone.voip.VoipCallGateway
import org.jarsi.arkphone.voip.linkFor
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/** One snapshot for the visible actions. Re-read the caches at the time of the tap. */
internal class CallRoutes(
    private val links: Map<String, ArkLink>,
    private val emergencyNumbers: EmergencyNumbers,
    gateway: VoipCallGateway?,
) {
    // At most one permission check per snapshot, and none for unlinked numbers.
    private val canStart by lazy { runCatching { gateway?.canStartCall() == true }.getOrDefault(false) }

    fun arkLinkFor(number: String): ArkLink? {
        if (links.isEmpty() || number.isBlank() || number.any { it == '*' || it == '#' }) return null
        // Check the map before asking telephony, so ordinary rows never need a platform call.
        val link = links.linkFor(number) ?: return null
        return link.takeIf { canStart && !emergencyNumbers.isEmergency(number) }
    }
}

/**
 * The one branch in the outgoing-call path. Every rejection lands on the same
 * answer — place the carrier call — because VoIP must never prevent a phone
 * call. Emergency numbers, USSD codes and every unlinked number take the
 * carrier path on the first check, with no network work and no added latency:
 * the link lookup is an in-memory map read.
 */
@Singleton
class CallRouter @Inject constructor(
    private val phoneCaller: PhoneCaller,
    private val settingsCache: SettingsCache,
    private val linkCache: ArkLinkCache,
    private val voipCallGateway: Optional<VoipCallGateway>,
    private val emergencyNumbers: EmergencyNumbers,
) {
    private fun routesFor(enabled: Boolean, links: Map<String, ArkLink>) =
        CallRoutes(if (enabled) links else emptyMap(), emergencyNumbers, voipCallGateway.orElse(null))

    internal val currentRoutes: CallRoutes
        get() = routesFor(settingsCache.ready && settingsCache.current.arkInternetCallsEnabled, linkCache.current)

    internal val routes = combine(
        settingsCache.loadedSettings.map { it.arkInternetCallsEnabled }.distinctUntilChanged(),
        linkCache.snapshots,
        ::routesFor,
    )

    /**
     * Returns false only when the call could not be placed at all.
     * [viaInternetAllowed] is false for callers that cannot host the VoIP
     * surfaces — a notification's BroadcastReceiver above all, where the
     * coordinator's startActivity would be a blocked trampoline.
     */
    fun placeCall(number: String, viaInternetAllowed: Boolean = true): Boolean {
        if (number.isBlank()) return false
        if (DIAG) record(E.route_begin) {
            phone(number)
            flag(K.allowed, viaInternetAllowed)
        }
        if (!viaInternetAllowed) return phoneCaller.placeCall(number)
        val link = currentRoutes.arkLinkFor(number) ?: run {
            if (DIAG) record(E.route_carrier) {
                phone(number)
                flag(K.ready, settingsCache.ready)
                flag(K.ark, settingsCache.current.arkInternetCallsEnabled)
                flag(K.linked, linkCache.current.linkFor(number) != null)
            }
            return phoneCaller.placeCall(number)
        }
        // A bug anywhere in the engine must still leave the user with a call.
        val started = runCatching {
            voipCallGateway.get().startCall(link) {
                if (DIAG) record(E.route_fallback) {
                    peer(link.code)
                    phone(number)
                }
                phoneCaller.placeCall(number)
            }
        }.getOrDefault(false)
        if (DIAG) record(E.route_attempt) {
            peer(link.code)
            flag(K.started, started)
        }
        if (started) return true
        return phoneCaller.placeCall(number)
    }

    /** Voicemail is always the operator's; there is no internet equivalent. */
    fun placeVoicemailCall(): Boolean = phoneCaller.placeVoicemailCall()
}
