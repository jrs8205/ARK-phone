package org.jarsi.arkphone.voip.telecom

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jarsi.arkphone.telecom.DisconnectError
import org.jarsi.arkphone.telecom.InCallAudioController
import org.jarsi.arkphone.telecom.SpeakerRoutes
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.util.sameCaller
import org.jarsi.arkphone.voip.ArkCallAdmission
import org.jarsi.arkphone.voip.ArkLink
import org.jarsi.arkphone.voip.IncomingArkCall
import org.jarsi.arkphone.voip.MICROPHONE_FAILED
import org.jarsi.arkphone.voip.VoipCallGateway
import org.jarsi.arkphone.voip.VoipCallState
import org.jarsi.arkphone.voip.VoipMediaSession
import org.jarsi.arkphone.voip.VoipMediaSessionFactory

/**
 * The reach-query budget before the call goes out over the carrier instead.
 * Field-measured: an FCM wake, cold process start and socket handshake take
 * 3–4 s on a locked phone, so 4 s lost the race by a hair; 7 s covers it and
 * still beats a carrier call's own setup time. The worker's reach watcher
 * (8 s) must outlive this.
 */
const val VOIP_REACH_TIMEOUT_MS: Long = 7_000L

/** How long a VoIP attempt may sit unanswered before the carrier takes over. */
const val VOIP_CONNECT_TIMEOUT_MS: Long = 15_000L

/** Once the callee's surfaces are provably up (the call-ringing frame), the
 *  attempt has earned a human answer window: a normal pick-up takes 20-30 s,
 *  and cutting over to the carrier mid-ring double-rings both ends. */
const val VOIP_RING_TIMEOUT_MS: Long = 30_000L

/** The callee's guard on a ring nothing ever ends. It must outlive the
 *  caller's ring window, so the caller decides carrier fallback first. */
const val VOIP_INCOMING_RING_TIMEOUT_MS: Long = 35_000L

/**
 * How long the callee holds the row of an unanswered incoming ARK call
 * before writing it. The caller's carrier fallback dials the moment Telecom
 * releases the ARK call, and that carrier call rings here 3–8 s later: a row
 * written at once sat next to the carrier row of the very same call, with a
 * missed-call notification for a call still ringing over the carrier (field
 * data 2026-08-09, 2026-08-20). A caller who simply gave up is logged after
 * the window.
 */
const val CARRIER_FALLBACK_GRACE_MS: Long = 20_000L

/** End reasons that are a deliberate outcome, not a failure to route around. */
private val DELIBERATE_END_REASONS =
    setOf("local-hangup", "local-reject", "rejected", "peer-hangup")

/** The callee declined on purpose: no carrier call can follow that. */
private const val LOCAL_REJECT_REASON = "local-reject"

/**
 * Owns the one VoIP call this phone can have at a time and drives every
 * surface it touches. The rule the whole design serves: any uncertainty on
 * this path degrades to a carrier call, never to silence.
 */
class VoipCallCoordinator(
    private val reachCheck: suspend (code: String, timeoutMs: Long) -> Boolean,
    private val sessionFactory: VoipMediaSessionFactory,
    private val telecom: VoipTelecom,
    private val ui: VoipCallUi,
    private val nicknameForCode: (String) -> String?,
    private val numberForCode: (String) -> String?,
    private val callLog: ArkCallLog,
    private val missedCalls: (ArkCallRecord) -> Unit,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val blockCheck: suspend (number: String?) -> Boolean = { false },
    private val hasMicPermission: () -> Boolean = { true },
    private val disconnectErrorFor: (reason: String) -> DisconnectError? = { null },
    private val awaitLinkCache: suspend () -> Unit = {},
    // Suspends until settings have actually loaded: the synchronous default
    // is true, and a cold FCM start read it before DataStore's first
    // emission — a disabled phone rang anyway.
    private val arkCallsEnabled: suspend () -> Boolean = { true },
    private val ringback: RingbackController = RingbackController.None,
    private val refreshLinkCache: suspend () -> Unit = {},
    /** The number (null when hidden) of each carrier call as it rings here. */
    private val carrierCallRinging: Flow<String?> = emptyFlow(),
) : VoipCallGateway, ArkCallAdmission {

    private var active: ActiveCall? = null

    /** Set while a backup restore swaps the identity: no ARK call may start under it. */
    private var heldForRestore = false

    /**
     * Counts restores. An incoming call that suspended on the link cache or
     * the rules while a whole restore came and went belongs to the identity
     * the client no longer runs under; the hold alone would be released by
     * the time it looks again.
     */
    private var restoreGeneration = 0

    override fun holdForRestore(): Boolean {
        // One restore at a time: a slow apply outlives its screen, and a
        // second one sharing the flag would be exposed by the first's release.
        if (active != null || heldForRestore) return false
        heldForRestore = true
        restoreGeneration++
        return true
    }

    override suspend fun releaseRestoreHold() {
        // The restore replaced the link table; the cache's collector may not
        // have caught up, and the next call is admitted against the cache.
        // A refresh that fails must not leave the hold stuck.
        try {
            refreshLinkCache()
        } catch (e: Exception) {
            Log.w(TAG, "ARK link cache refresh after restore failed", e)
        } finally {
            heldForRestore = false
        }
    }

    private class ActiveCall(
        val handle: VoipCallHandle,
        val direction: VoipCallDirection,
        val session: VoipMediaSession,
        val sessionScope: CoroutineScope,
        val onFallbackToCarrier: (() -> Unit)?,
        var stateJob: Job? = null,
        var timeoutJob: Job? = null,
        var answered: Boolean = false,
        var answeredByUser: Boolean = false,
        val registered: CompletableDeferred<Unit> = CompletableDeferred(),
        var answering: CompletableDeferred<Boolean>? = null,
        var serviceTimer: Job? = null,
        var microphoneReady: Boolean = false,
        /** Set when the platform withdrew the call; ring() checks it. */
        var telecomFailed: Boolean = false,
        var ringbackJob: Job? = null,
        var routes: SpeakerRoutes? = null,
        var followAutomaticRoute: Boolean = false,
        var muted: Boolean = false,
        var speaker: Boolean = false,
        var earpiece: Boolean = true,
    )

    /**
     * The one funnel for every answer/reject/hang-up surface (call screen,
     * notification, Bluetooth): answering must also reach Telecom, and an
     * answer press must survive into the call-log row even when the media
     * never connects.
     */
    private inner class SessionActions(private val session: VoipMediaSession) : VoipCallActions {
        var call: ActiveCall? = null
        override fun answer() {
            call?.let { beginAnswer(it, system = false) }
        }
        override fun reject() = session.reject()
        override fun hangUp() = session.hangUp()
    }

    private fun beginAnswer(call: ActiveCall, system: Boolean): CompletableDeferred<Boolean> {
        if (active !== call || call.direction != VoipCallDirection.INCOMING ||
            call.session.state.value is VoipCallState.Ended
        ) return CompletableDeferred(false)
        call.answering?.let { return it }
        val answer = CompletableDeferred<Boolean>()
        call.answering = answer
        if (!hasMicPermission()) {
            call.session.microphoneFailed()
            answer.complete(false)
            return answer
        }
        // A system answer can race registration and the first service delivery.
        // An answer supersedes any still-pending ring, never the reverse.
        ui.silenceRinging(call.handle)
        requestService(call, microphone = true) { ready ->
            if (ready) {
                call.answeredByUser = true
                if (!system) telecom.answered(call.handle.id)
                call.session.answer()
            }
            answer.complete(ready)
        }
        return answer
    }

    private fun requestService(call: ActiveCall, microphone: Boolean, complete: (Boolean) -> Unit) {
        call.serviceTimer?.cancel()
        var delivered = false
        fun result(ok: Boolean) {
            if (delivered || active !== call || call.session.state.value is VoipCallState.Ended) return
            if (!microphone && call.answering != null) return
            delivered = true
            call.serviceTimer?.cancel()
            val ready = ok && (!microphone || hasMicPermission())
            if (microphone) call.microphoneReady = ready
            if (!ready) call.session.microphoneFailed()
            complete(ready)
        }
        // Bound both a swallowed start and a lost delivery below Telecom's 5 s callback limit.
        call.serviceTimer = scope.launch {
            delay(3_000)
            Log.w(TAG, "ARK service delivery timed out microphone=$microphone")
            result(false)
        }
        try {
            ui.startCallService(call.handle, microphone, ::result)
        } catch (e: RuntimeException) {
            if (delivered) throw e
            Log.w(TAG, "ARK service request refused", e)
            result(false)
        }
    }

    /** Each call gets a child scope so a dead session cannot keep collecting. */
    private fun newSessionScope() = CoroutineScope(scope.coroutineContext + Job())

    override fun canStartCall(): Boolean = hasMicPermission()

    override fun startCall(link: ArkLink, onFallbackToCarrier: () -> Unit): Boolean {
        Log.i(TAG, "ARK startCall to=${link.code} active=${active != null}")
        if (active != null) return false
        if (heldForRestore) {
            Log.i(TAG, "ARK startCall refused: restore in progress")
            return false
        }
        // Without microphone permission there is no usable internet call to offer.
        if (!canStartCall()) {
            Log.i(TAG, "ARK startCall refused: no mic permission")
            return false
        }
        val id = java.util.UUID.randomUUID().toString()
        val sessionScope = newSessionScope()
        val session = sessionFactory.create(link.code, null, emptyList(), -1L, null, false, sessionScope)
        val actions = SessionActions(session)
        val handle = VoipCallHandle(
            id = id,
            number = link.number,
            displayName = link.nickname,
            direction = VoipCallDirection.OUTGOING,
            actions = actions,
            clock = clock,
            disconnectErrorFor = disconnectErrorFor,
        )
        val call =
            ActiveCall(handle, VoipCallDirection.OUTGOING, session, sessionScope, onFallbackToCarrier)
        actions.call = call
        // Installed BEFORE Telecom: addCall runs on an immediate dispatcher,
        // so an inline refusal can reach onTelecomFailed before this method
        // resumes — the callback must find the call it is failing.
        active = call
        if (!addToTelecom(call)) {
            Log.i(TAG, "ARK startCall telecom refused")
            active = null
            sessionScope.cancel()
            return false
        }
        // An inline refusal (addCall failing before its first suspension on
        // Main.immediate) has already finished this call and started the
        // carrier fallback; opening surfaces for the dead handle would leave
        // a call nothing can ever remove.
        if (active !== call) return true
        ui.added(handle)
        attachAudio(call)
        ui.openCallScreen()
        observe(call)
        requestService(call, microphone = true) { ready ->
            if (ready) dial(call, link)
        }
        return true
    }

    private fun dial(call: ActiveCall, link: ArkLink) {
        val session = call.session
        // The TURN fetch runs alongside the reach check: the callee's wake
        // window after a reach reply is short, and an offer that waited for
        // its own TURN round trip arrived at a phone already back asleep
        // (field-hit 2026-09-21 16:12).
        session.prepare()
        scope.launch {
            // The screen is already up; the pre-check runs behind it.
            val reachable = runCatching { reachCheck(link.code, VOIP_REACH_TIMEOUT_MS) }
                .getOrDefault(false)
            if (active !== call) return@launch
            if (!reachable) {
                fallBack(call)
                return@launch
            }
            session.placeCall()
            armConnectTimeout(call)
        }
    }

    /**
     * A call reconciled out of the inbox flush. Every dropped offer here is
     * safe by fallback: the caller's connect timeout hands the same call to
     * the carrier, so this phone still rings — just not over ARK.
     */
    fun onIncoming(call: IncomingArkCall) {
        Log.i(TAG, "ARK onIncoming from=${call.fromCode} active=${active != null}")
        if (active != null) return
        if (heldForRestore) {
            Log.i(TAG, "ARK onIncoming dropped: restore in progress")
            return
        }
        val generation = restoreGeneration
        scope.launch {
            // A cold-start flush can beat Room's first link emission, and an
            // unlinked verdict off an empty cache would drop a legitimate
            // call the worker has already dequeued.
            awaitLinkCache()
            if (!arkCallsEnabled()) {
                Log.i(TAG, "ARK onIncoming dropped: internet calls disabled")
                return@launch
            }
            // Preserve admission policy. Recheck at answer and after promotion.
            if (!hasMicPermission()) {
                Log.i(TAG, "ARK onIncoming dropped: no mic permission")
                return@launch
            }
            val number = numberForCode(call.fromCode)
            val nickname = nicknameForCode(call.fromCode)
            if (number == null && nickname == null) {
                // Knowing the code is not an invitation: without a local link
                // this account has no business ringing this phone.
                Log.i(TAG, "ARK onIncoming dropped: no local link")
                return@launch
            }
            // The same rules a carrier call answers to; an evaluator fault
            // must not silence a linked caller.
            val blocked = runCatching { blockCheck(number) }.getOrDefault(false)
            if (blocked) {
                Log.i(TAG, "ARK onIncoming dropped: blocked")
                return@launch
            }
            // Re-checked after the suspensions above: a restore may have
            // taken the hold — or come and gone — while the link cache or
            // the rules were loading.
            if (active != null || heldForRestore || generation != restoreGeneration) {
                Log.i(TAG, "ARK onIncoming dropped: restore during admission")
                return@launch
            }
            ring(call, number, nickname)
        }
    }

    private fun ring(call: IncomingArkCall, number: String?, nickname: String?) {
        val id = java.util.UUID.randomUUID().toString()
        val sessionScope = newSessionScope()
        val session = sessionFactory.create(
            call.fromCode,
            call.offerSdp,
            call.iceCandidates,
            call.sinceSeq,
            call.callId,
            call.technicalEnds,
            sessionScope,
        )
        val actions = SessionActions(session)
        val handle = VoipCallHandle(
            id = id,
            number = number,
            displayName = nickname,
            direction = VoipCallDirection.INCOMING,
            actions = actions,
            clock = clock,
            disconnectErrorFor = disconnectErrorFor,
        )
        val activeCall = ActiveCall(
            handle,
            VoipCallDirection.INCOMING,
            session,
            sessionScope,
            onFallbackToCarrier = null,
        )
        actions.call = activeCall
        active = activeCall
        if (!addToTelecom(activeCall)) {
            Log.i(TAG, "ARK onIncoming telecom refused")
            active = null
            sessionScope.cancel()
            return
        }
        if (activeCall.telecomFailed) {
            // An inline refusal already hung the session up; opening the
            // ring surfaces would blip a ring and announcement for a dead
            // call. The observer still runs so the Ended state finishes it.
            observe(activeCall)
            return
        }
        ui.added(handle)
        attachAudio(activeCall)
        observe(activeCall)
        armConnectTimeout(activeCall, VOIP_INCOMING_RING_TIMEOUT_MS)
        scope.launch {
            // Telecom starts watching for CallStyle when registration completes.
            // Posting before that point can miss the five-second delegation window.
            val registered = withTimeoutOrNull(5_000) { activeCall.registered.await() }
            if (active !== activeCall || activeCall.answering != null) return@launch
            if (registered == null) {
                session.microphoneFailed()
                return@launch
            }
            requestService(activeCall, microphone = false) { ready ->
                if (ready) {
                    session.notifyRinging()
                    ui.openCallScreen()
                    Log.i(TAG, "ARK incoming ringing id=$id")
                }
            }
        }
    }

    private fun attachAudio(call: ActiveCall) {
        ui.attachAudioControls(object : InCallAudioController {
            override fun applyMuted(muted: Boolean) {
                call.muted = muted
                call.session.setMicEnabled(!muted)
                ui.audioStateChanged(muted, call.speaker, call.earpiece)
            }

            override fun applyRoute(speaker: Boolean) {
                call.followAutomaticRoute = false
                call.speaker = speaker
                call.earpiece = !speaker
                telecom.requestSpeaker(call.handle.id, speaker)
                ui.audioStateChanged(call.muted, speaker)
            }

            override fun requestAutomaticSpeaker() {
                if (active !== call || call.routes?.canSwitch != true) return
                call.followAutomaticRoute = true
                telecom.requestAutomaticSpeaker(call.handle.id)
            }
        })
        call.routes?.let { ui.routesChanged(call.handle.id, it) }
    }

    private fun addToTelecom(call: ActiveCall): Boolean = telecom.add(
        call.handle,
        onReady = {
            // An outgoing call asks for mic access while still visible. If it
            // beat registration, refresh CallStyle once Telecom can see it.
            if (active === call && call.registered.complete(Unit) &&
                call.direction == VoipCallDirection.OUTGOING && call.microphoneReady
            ) ui.showOngoing(call.handle)
        },
        onSystemAnswer = { beginAnswer(call, system = true).await() },
        onSystemDisconnect = { call.session.hangUp() },
        onRoutes = routes@{ snapshot ->
            if (active !== call) return@routes
            call.routes = snapshot
            if (call.followAutomaticRoute) {
                call.speaker = snapshot.speaker
                call.earpiece = snapshot.earpiece
                ui.audioStateChanged(call.muted, call.speaker, call.earpiece)
            }
            ui.routesChanged(call.handle.id, snapshot)
        },
        onFailed = { onTelecomFailed(call) },
    )

    /** The platform withdrew a call it first accepted (async addCall refusal). */
    private fun onTelecomFailed(call: ActiveCall) {
        if (active !== call) return
        call.telecomFailed = true
        Log.i(TAG, "ARK telecom failed id=${call.handle.id}")
        if (call.direction == VoipCallDirection.OUTGOING && !call.answered) {
            fallBack(call)
        } else {
            call.session.hangUp()
        }
    }

    private fun observe(call: ActiveCall) {
        if (call.direction == VoipCallDirection.OUTGOING) {
            call.ringbackJob = scope.launch {
                call.session.peerRinging.collect { ringing ->
                    if (ringing) {
                        ringback.start()
                        // An audibly ringing call has earned a human answer
                        // window; the connect timeout would cut it mid-ring.
                        armConnectTimeout(call, VOIP_RING_TIMEOUT_MS)
                    } else {
                        ringback.stop()
                    }
                }
            }
        }
        call.stateJob = scope.launch {
            call.session.state.collect { state ->
                if (state == VoipCallState.InCall && !call.microphoneReady) {
                    call.session.microphoneFailed()
                    return@collect
                }
                call.handle.onState(state)
                if (state == VoipCallState.InCall) telecom.setActive(call.handle.id)
                ui.changed()
                when (state) {
                    VoipCallState.InCall -> {
                        call.answered = true
                        call.timeoutJob?.cancel()
                        ui.showOngoing(call.handle)
                    }
                    is VoipCallState.Ended ->
                        if (shouldFallBack(call, state.reason)) fallBack(call) else finish(call)
                    else -> Unit
                }
            }
        }
    }

    /**
     * An outgoing attempt that died before anyone answered, for any reason
     * that was not a deliberate choice, still owes the user a phone call.
     */
    private fun shouldFallBack(call: ActiveCall, reason: String): Boolean =
        call.onFallbackToCarrier != null &&
            !call.answered &&
            reason !in DELIBERATE_END_REASONS

    private fun armConnectTimeout(call: ActiveCall, timeoutMs: Long = VOIP_CONNECT_TIMEOUT_MS) {
        call.timeoutJob?.cancel()
        call.timeoutJob = scope.launch {
            delay(timeoutMs)
            if (active !== call || call.answered) return@launch
            if (call.direction == VoipCallDirection.OUTGOING) {
                fallBack(call)
            } else {
                // The callee's guard on a ring nothing ever ended: the phone
                // rang and nobody answered, so this is a missed call — the
                // observer records it off the hang-up's Ended state. Only an
                // outgoing attempt has a carrier to fall back to.
                call.session.hangUp()
            }
        }
    }

    /** Tears the VoIP attempt down and hands the call to the carrier. */
    private fun fallBack(call: ActiveCall) {
        // The hang-up below ends the session synchronously, and on
        // Main.immediate its Ended state reaches the observer INLINE — which
        // read it as a deliberate local hang-up, logged a 0 s ARK row and
        // dialed the carrier before Telecom had released the ARK call
        // (field-hit 2026-09-21 16:12). The observer has nothing left to do
        // for a call that is being handed over.
        call.stateJob?.cancel()
        // The session must die BEFORE the carrier dials: cancelling the scope
        // alone closes nothing, so the peer would keep ringing an attempt the
        // adapter of which stays live under the carrier call.
        call.session.hangUp()
        // A carrier fallback is one call from the user's point of view — the
        // carrier call makes the only history row. Dialing waits for Telecom
        // to release the ARK call, or the platform rejects the fallback as a
        // second concurrent call.
        finish(call, recordRow = false, afterTelecomReleased = call.onFallbackToCarrier)
    }

    private fun finish(
        call: ActiveCall,
        recordRow: Boolean = true,
        afterTelecomReleased: (() -> Unit)? = null,
    ) {
        if (active !== call) {
            afterTelecomReleased?.invoke()
            return
        }
        active = null
        call.registered.cancel()
        call.answering?.complete(false)
        call.serviceTimer?.cancel()
        call.timeoutJob?.cancel()
        call.stateJob?.cancel()
        // Cancel before the stop: a collect still running could restart the
        // tone over a call that is already gone.
        call.ringbackJob?.cancel()
        ringback.stop()
        call.sessionScope.cancel()
        telecom.remove(call.handle.id) { afterTelecomReleased?.invoke() }
        ui.detachAudioControls()
        ui.stopCallService()
        ui.clearNotification()
        ui.removed(call.handle.id)
        if (!recordRow) return
        val ended = call.handle.state as? VoipCallState.Ended ?: return
        val record = arkCallRecordOf(
            handle = call.handle,
            direction = call.direction,
            endReason = ended.reason,
            endedAtMillis = clock.nowMillis(),
            answeredByUser = call.answeredByUser && ended.reason != MICROPHONE_FAILED,
        )
        val neverConnected = call.handle.connectTimeMillis == 0L
        if (call.direction == VoipCallDirection.INCOMING && neverConnected &&
            ended.reason != LOCAL_REJECT_REASON
        ) {
            holdForCarrierFallback(record)
        } else {
            write(record)
        }
    }

    private fun write(record: ArkCallRecord) {
        callLog.record(record)
        if (record.type == ArkCallType.MISSED) missedCalls(record)
    }

    /**
     * The callee's side of the caller's carrier fallback: the attempt rang
     * here (or was answered and lost its media) and the same call is now on
     * its way over the carrier, which writes its own row. Runs in the
     * coordinator's scope — the call's session scope is already cancelled,
     * and the next call must not wait on this. Process death inside the
     * window loses the row; accepted, since the dialer process stays up for
     * the carrier call that is coming.
     */
    private fun holdForCarrierFallback(record: ArkCallRecord) {
        scope.launch {
            // A feed that completes (the default is empty) is no carrier call
            // either: first() would throw past the timeout and lose the row.
            val carrierCaller = withTimeoutOrNull(CARRIER_FALLBACK_GRACE_MS) {
                carrierCallRinging.firstOrNull { number -> isSameCaller(record.number, number) }
            }
            if (carrierCaller != null) {
                Log.i(TAG, "ARK row dropped: carrier call from the same caller")
            } else {
                write(record)
            }
        }
    }

    private fun isSameCaller(arkNumber: String?, carrierNumber: String?): Boolean =
        arkNumber != null && carrierNumber != null && sameCaller(arkNumber, carrierNumber)

    private companion object {
        const val TAG = "ArkPhone"
    }
}
