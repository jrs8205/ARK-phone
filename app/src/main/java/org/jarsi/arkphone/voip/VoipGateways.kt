package org.jarsi.arkphone.voip

/** What `POST /register` returns: the ARK code and the one-shot device token. */
data class ArkRegistration(val code: String, val deviceToken: String)

/** What `GET /account/<code>` returns. */
data class ArkAccount(val code: String, val nickname: String, val publicKey: String)

/** Outcome of a directory lookup: the worker answering that no such code
 *  exists is not the same thing as never reaching the worker at all. */
sealed interface ArkLookupResult {
    data class Found(val account: ArkAccount) : ArkLookupResult
    data object NotFound : ArkLookupResult
    data object Failed : ArkLookupResult
}

/**
 * Identity and directory operations. Bound only in builds that carry the VoIP
 * engine; a release build resolves `Optional.empty()` and every ARK surface
 * hides itself.
 */
interface VoipAccountGateway {
    /** Registers this device, persists the device token, returns null on failure. */
    suspend fun register(nickname: String): ArkRegistration?

    /** Directory lookup for a code the user typed. */
    suspend fun lookUp(code: String): ArkLookupResult
}

/**
 * Outgoing-call handoff. [startCall] returns false when the engine cannot take
 * the call at all, in which case the caller MUST place a carrier call — VoIP
 * never prevents a phone call. When it returns true the engine owns the call
 * and invokes [onFallbackToCarrier] itself if the attempt fails before the
 * peer answers.
 */
interface VoipCallGateway {
    /** Whether microphone access allows an outgoing attempt. [startCall] checks again at admission. */
    fun canStartCall(): Boolean

    fun startCall(link: ArkLink, onFallbackToCarrier: () -> Unit): Boolean
}

/**
 * A backup restore swaps the identity the signaling client is dialled
 * under; a call live across the swap loses its answer, candidate and
 * hang-up frames. The restore holds admission for the whole apply: none
 * may be live when it starts, none may start while it runs. Both methods
 * run on the main thread, the call coordinator's own, so the check and
 * the hold cannot interleave with a call being admitted.
 */
interface ArkCallAdmission {
    /** False, and nothing held, while an ARK call is live — ringing included. */
    fun holdForRestore(): Boolean

    suspend fun releaseRestoreHold()
}
