package org.jarsi.arkphone.voip.telecom

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.telecom.DisconnectError
import org.jarsi.arkphone.telecom.InCallAudioController
import org.jarsi.arkphone.telecom.SpeakerRoutes
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.util.sameCaller
import org.jarsi.arkphone.voip.ArkCallAdmission
import org.jarsi.arkphone.voip.ArkLink
import org.jarsi.arkphone.voip.IncomingArkCall
import org.jarsi.arkphone.voip.MICROPHONE_FAILED
import org.jarsi.arkphone.voip.ReachResult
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
    private val reachCheck: suspend (code: String, timeoutMs: Long) -> ReachResult,
    private val sessionFactory: VoipMediaSessionFactory,
    private val telecom: VoipTelecom,
    private val ui: VoipCallUi,
    private val linksForCode: (String) -> List<ArkLink>,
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
    private val cachedName: (List<String>) -> String? = { null },
    private val contactName: suspend (List<String>) -> String? = { null },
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
        var name: Deferred<String>? = null,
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
        if (DIAG) record(E.call_answer) {
            localId(call.handle.id)
            flag(K.system, system)
        }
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
        if (DIAG && call.serviceTimer?.isActive == true) record(E.timer_service_cancel) {
            localId(call.handle.id)
        }
        call.serviceTimer?.cancel()
        var delivered = false
        fun result(ok: Boolean) {
            if (delivered || active !== call || call.session.state.value is VoipCallState.Ended) return
            if (!microphone && call.answering != null) return
            delivered = true
            if (DIAG && call.serviceTimer?.isActive == true) record(E.timer_service_cancel) {
                localId(call.handle.id)
            }
            call.serviceTimer?.cancel()
            val ready = ok && (!microphone || hasMicPermission())
            if (DIAG) record(E.service_ready) {
                localId(call.handle.id)
                flag(K.microphone, microphone)
                flag(K.ready, ready)
            }
            if (microphone) call.microphoneReady = ready
            if (!ready) call.session.microphoneFailed()
            complete(ready)
        }
        // Bound both a swallowed start and a lost delivery below Telecom's 5 s callback limit.
        if (DIAG) record(E.timer_service_arm) {
            localId(call.handle.id)
            flag(K.microphone, microphone)
            num(K.timeoutMs, 3000)
        }
        call.serviceTimer = scope.launch {
            delay(3_000)
            if (DIAG) record(E.timer_service_fire) { localId(call.handle.id) }
            Log.w(TAG, "ARK service delivery timed out microphone=$microphone")
            result(false)
        }
        try {
            ui.startCallService(call.handle, microphone, ::result)
        } catch (e: RuntimeException) {
            if (delivered) throw e
            if (DIAG) record(E.service_refused) {
                localId(call.handle.id)
                failure(e)
            }
            Log.w(TAG, "ARK service request refused", e)
            result(false)
        }
    }

    /** Each call gets a child scope so a dead session cannot keep collecting. */
    private fun newSessionScope() = CoroutineScope(scope.coroutineContext + Job())

    // Core-Telecom snapshots the name at addCall. Start the fresh read alongside
    // admission, but never wait for the contacts provider on the ring path.
    private class Name(val numbers: List<String>, var current: String) {
        val resolved = CompletableDeferred<String>()
        // A single link can use the screen's normal number lookup immediately.
        // More than one must first have a confirmed common owner.
        var canIdentify = numbers.size == 1
    }

    private fun resolveName(links: List<ArkLink>, fallback: String): Name {
        val numbers = links.map { it.number }.distinct()
        val name = Name(numbers, cachedName(numbers) ?: fallback)
        if (numbers.isEmpty()) {
            name.resolved.complete(fallback)
            return name
        }
        val began = traceTime()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val found = try {
                contactName(numbers)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (DIAG) record(E.call_contact) { flag(K.ark, true); since(began); flag(K.matched, found != null) }
            name.current = found?.takeUnless { it.isBlank() } ?: fallback
            if (found != null) name.canIdentify = true
            name.resolved.complete(name.current)
        }
        return name
    }

    private fun followName(call: ActiveCall, name: Name) {
        call.name = name.resolved
        call.sessionScope.launch {
            val actual = name.resolved.await()
            if (active !== call) return@launch
            if (actual == call.handle.displayName && name.canIdentify == call.handle.canIdentify) return@launch
            call.handle.canIdentify = name.canIdentify
            call.handle.displayName = actual
            ui.nameChanged(call.handle)
        }
    }

    override fun canStartCall(): Boolean = hasMicPermission()

    override fun startCall(link: ArkLink, onFallbackToCarrier: () -> Unit): Boolean {
        if (DIAG) record(E.call_outgoing) {
            peer(link.code)
            flag(K.busy, active != null)
        }
        Log.i(TAG, "ARK startCall to=${link.code} active=${active != null}")
        if (active != null) return false
        if (heldForRestore) {
            if (DIAG) record(E.call_restore)
            Log.i(TAG, "ARK startCall refused: restore in progress")
            return false
        }
        // Without microphone permission there is no usable internet call to offer.
        if (!canStartCall()) {
            if (DIAG) record(E.call_no_mic)
            Log.i(TAG, "ARK startCall refused: no mic permission")
            return false
        }
        val id = java.util.UUID.randomUUID().toString()
        val sessionScope = newSessionScope()
        val session = sessionFactory.create(link.code, null, emptyList(), -1L, null, false, sessionScope)
        if (DIAG) record(E.call_bind) {
            localId(id)
            ref(K.session, session)
        }
        val links = linksForCode(link.code)
        val name = resolveName(links.takeIf { group -> group.any { it.number == link.number } }.orEmpty(), link.nickname)
        val actions = SessionActions(session)
        val handle = VoipCallHandle(
            id = id,
            number = link.number,
            displayName = name.current,
            canIdentify = name.canIdentify,
            linkedNumbers = name.numbers,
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
            if (DIAG) record(E.call_refused) { localId(id) }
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
        followName(call, name)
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
            val began = traceTime()
            if (DIAG) record(E.timer_reach_arm) {
                localId(call.handle.id)
                peer(link.code)
                num(K.timeoutMs, VOIP_REACH_TIMEOUT_MS)
            }
            val result = runCatching { reachCheck(link.code, VOIP_REACH_TIMEOUT_MS) }
                .getOrDefault(ReachResult.FAILED)
            val reachable = result == ReachResult.ONLINE
            if (DIAG) record(E.timer_reach_done) {
                localId(call.handle.id)
                flag(K.reachable, reachable)
                since(began)
            }
            if (active !== call) return@launch
            if (!reachable) {
                if (DIAG) record(E.fallback_reach) {
                    localId(call.handle.id)
                    choice(K.reachResult, result)
                    since(began)
                }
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
        if (DIAG) record(E.call_incoming) {
            peer(call.fromCode)
            callId(call.callId)
            flag(K.busy, active != null)
        }
        Log.i(TAG, "ARK onIncoming from=${call.fromCode} active=${active != null}")
        if (active != null) {
            if (DIAG) record(E.call_drop_busy) { callId(call.callId) }
            return call.handled()
        }
        if (heldForRestore) {
            if (DIAG) record(E.call_drop_restore) {
                callId(call.callId)
                flag(K.busy, active != null)
            }
            Log.i(TAG, "ARK onIncoming dropped: restore in progress")
            return call.handled()
        }
        val generation = restoreGeneration
        scope.launch {
            // A cold-start flush can beat Room's first link emission, and an
            // unlinked verdict off an empty cache would drop a legitimate
            // call the worker has already dequeued.
            val began = traceTime()
            if (DIAG) record(E.call_wait_links) { callId(call.callId) }
            awaitLinkCache()
            if (DIAG) record(E.call_links) {
                callId(call.callId)
                since(began)
            }
            if (!arkCallsEnabled()) {
                if (DIAG) record(E.call_drop_disabled) {
                    callId(call.callId)
                    flag(K.busy, active != null)
                }
                Log.i(TAG, "ARK onIncoming dropped: internet calls disabled")
                return@launch call.handled()
            }
            // Preserve admission policy. Recheck at answer and after promotion.
            if (!hasMicPermission()) {
                if (DIAG) record(E.call_drop_mic) {
                    callId(call.callId)
                    flag(K.busy, active != null)
                }
                Log.i(TAG, "ARK onIncoming dropped: no mic permission")
                return@launch call.handled()
            }
            val links = linksForCode(call.fromCode)
            if (links.isEmpty()) {
                // Knowing the code is not an invitation: without a local link
                // this account has no business ringing this phone.
                if (DIAG) record(E.call_drop_unlinked) {
                    callId(call.callId)
                    flag(K.busy, active != null)
                }
                Log.i(TAG, "ARK onIncoming dropped: no local link")
                return@launch call.handled()
            }
            // Routing, rules and callback records still use the original first link.
            // The stricter common-owner test applies only to contact identity.
            val number = links.first().number
            val name = resolveName(links, links.first().nickname)
            // The same rules a carrier call answers to; an evaluator fault
            // must not silence a linked caller.
            val blocked = runCatching { blockCheck(number) }.getOrDefault(false)
            if (blocked) {
                if (DIAG) record(E.call_drop_blocked) {
                    callId(call.callId)
                    flag(K.busy, active != null)
                }
                Log.i(TAG, "ARK onIncoming dropped: blocked")
                return@launch call.handled()
            }
            // Re-checked after the suspensions above: a restore may have
            // taken the hold — or come and gone — while the link cache or
            // the rules were loading.
            if (active != null || heldForRestore || generation != restoreGeneration || !call.stillCurrent()) {
                if (DIAG) record(E.call_drop_changed) {
                    callId(call.callId)
                    flag(K.busy, active != null)
                }
                Log.i(TAG, "ARK onIncoming dropped: restore during admission")
                return@launch call.handled()
            }
            if (DIAG) record(E.call_admit) {
                callId(call.callId)
                phone(number)
                since(began)
            }
            ring(call, number, name)
            call.handled()
        }
    }

    private fun ring(call: IncomingArkCall, number: String?, name: Name) {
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
        if (DIAG) record(E.call_bind) {
            localId(id)
            ref(K.session, session)
        }
        val actions = SessionActions(session)
        val handle = VoipCallHandle(
            id = id,
            number = number,
            displayName = name.current,
            canIdentify = name.canIdentify,
            linkedNumbers = name.numbers,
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
            if (DIAG) record(E.call_incoming_refused) {
                localId(id)
                callId(call.callId)
            }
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
        followName(activeCall, name)
        attachAudio(activeCall)
        observe(activeCall)
        armConnectTimeout(activeCall, VOIP_INCOMING_RING_TIMEOUT_MS)
        scope.launch {
            // Telecom starts watching for CallStyle when registration completes.
            // Posting before that point can miss the five-second delegation window.
            if (DIAG) record(E.timer_registration_arm) {
                localId(id)
                num(K.timeoutMs, 5000)
            }
            val registered = withTimeoutOrNull(5_000) { activeCall.registered.await() }
            if (DIAG) record(if (registered == null) E.timer_registration_fire else E.timer_registration_cancel) {
                localId(id)
            }
            if (active !== activeCall || activeCall.answering != null) return@launch
            if (registered == null) {
                session.microphoneFailed()
                return@launch
            }
            requestService(activeCall, microphone = false) { ready ->
                if (ready) {
                    session.notifyRinging()
                    ui.openCallScreen()
                    call.ringing()
                    if (DIAG) record(E.call_ringing) {
                        localId(id)
                        callId(call.callId)
                    }
                    Log.i(TAG, "ARK incoming ringing id=$id")
                }
            }
        }
    }

    private fun attachAudio(call: ActiveCall) {
        ui.attachAudioControls(object : InCallAudioController {
            override fun applyMuted(muted: Boolean) {
                if (DIAG) record(E.audio_mute) {
                    localId(call.handle.id)
                    flag(K.muted, muted)
                }
                call.muted = muted
                call.session.setMicEnabled(!muted)
                ui.audioStateChanged(muted, call.speaker, call.earpiece)
            }

            override fun applyRoute(speaker: Boolean) {
                if (DIAG) record(E.audio_speaker) {
                    localId(call.handle.id)
                    flag(K.speaker, speaker)
                }
                call.followAutomaticRoute = false
                call.speaker = speaker
                call.earpiece = !speaker
                telecom.requestSpeaker(call.handle.id, speaker)
                ui.audioStateChanged(call.muted, speaker)
            }

            override fun requestAutomaticSpeaker() {
                if (DIAG) record(E.audio_auto) { localId(call.handle.id) }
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
            if (DIAG) record(E.audio_routes) {
                localId(call.handle.id)
                flag(K.speaker, snapshot.speaker)
                flag(K.earpiece, snapshot.earpiece)
            }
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
        if (DIAG) record(E.call_telecom_failed) { localId(call.handle.id) }
        Log.i(TAG, "ARK telecom failed id=${call.handle.id}")
        if (call.direction == VoipCallDirection.OUTGOING && !call.answered) {
            if (DIAG) record(E.fallback_telecom) { localId(call.handle.id) }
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
                        if (DIAG) record(E.audio_ringback_start) { localId(call.handle.id) }
                        ringback.start()
                        // An audibly ringing call has earned a human answer
                        // window; the connect timeout would cut it mid-ring.
                        armConnectTimeout(call, VOIP_RING_TIMEOUT_MS)
                    } else {
                        if (DIAG) record(E.audio_ringback_stop) { localId(call.handle.id) }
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
                if (DIAG) record(E.call_state) {
                    localId(call.handle.id)
                    callState(state)
                }
                call.handle.onState(state)
                if (state == VoipCallState.InCall) telecom.setActive(call.handle.id)
                ui.changed()
                when (state) {
                    VoipCallState.InCall -> {
                        call.answered = true
                        if (DIAG && call.timeoutJob?.isActive == true) record(E.timer_call_cancel) {
                            localId(call.handle.id)
                        }
                        call.timeoutJob?.cancel()
                        ui.showOngoing(call.handle)
                    }
                    is VoipCallState.Ended ->
                        if (shouldFallBack(call, state.reason)) {
                            if (DIAG) record(E.fallback_end) {
                                localId(call.handle.id)
                                reason(state.reason)
                            }
                            fallBack(call)
                        } else finish(call)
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
        if (DIAG && call.timeoutJob?.isActive == true) record(E.timer_call_cancel) {
            localId(call.handle.id)
        }
        call.timeoutJob?.cancel()
        if (DIAG) record(E.timer_call_arm) {
            localId(call.handle.id)
            num(K.timeoutMs, timeoutMs)
            choice(K.direction, call.direction)
        }
        call.timeoutJob = scope.launch {
            delay(timeoutMs)
            if (DIAG) record(E.timer_call_fire) {
                localId(call.handle.id)
                num(K.timeoutMs, timeoutMs)
            }
            if (active !== call || call.answered) return@launch
            if (call.direction == VoipCallDirection.OUTGOING) {
                if (DIAG) record(E.fallback_timeout) {
                    localId(call.handle.id)
                    num(K.timeoutMs, timeoutMs)
                }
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
        if (DIAG) record(E.call_finish) {
            localId(call.handle.id)
            flag(K.answered, call.answered)
            flag(K.registered, call.registered.isCompleted)
        }
        if (DIAG && call.registered.isActive) record(E.timer_registration_abort) { localId(call.handle.id) }
        call.registered.cancel()
        call.answering?.complete(false)
        if (DIAG && call.serviceTimer?.isActive == true) record(E.timer_service_cancel) {
            localId(call.handle.id)
        }
        call.serviceTimer?.cancel()
        if (DIAG && call.timeoutJob?.isActive == true) record(E.timer_call_cancel) {
            localId(call.handle.id)
        }
        call.timeoutJob?.cancel()
        call.stateJob?.cancel()
        // Cancel before the stop: a collect still running could restart the
        // tone over a call that is already gone.
        call.ringbackJob?.cancel()
        if (DIAG) record(E.audio_ringback_stop) { localId(call.handle.id) }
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
            holdForCarrierFallback(record, call.name)
        } else {
            write(record, call.name)
        }
    }

    private fun write(record: ArkCallRecord, name: Deferred<String>?) {
        // A very quick reject can precede the lookup. Bound only the log write,
        // never teardown, the carrier merge window, or admission of another call.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val resolved = withTimeoutOrNull(2_000) { name?.await() }
            write(record.copy(displayName = resolved ?: record.displayName))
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
    private fun holdForCarrierFallback(record: ArkCallRecord, name: Deferred<String>?) {
        scope.launch {
            // A feed that completes (the default is empty) is no carrier call
            // either: first() would throw past the timeout and lose the row.
            if (DIAG) record(E.timer_grace_arm) {
                phone(record.number)
                num(K.timeoutMs, CARRIER_FALLBACK_GRACE_MS)
            }
            val started = traceTime()
            val carrierCaller = withTimeoutOrNull(CARRIER_FALLBACK_GRACE_MS) {
                carrierCallRinging.firstOrNull { number -> isSameCaller(record.number, number) }
            }
            if (DIAG) record(E.timer_grace_done) {
                phone(record.number)
                flag(K.matched, carrierCaller != null)
                since(started)
            }
            if (carrierCaller != null) {
                Log.i(TAG, "ARK row dropped: carrier call from the same caller")
            } else {
                write(record, name)
            }
        }
    }

    private fun isSameCaller(arkNumber: String?, carrierNumber: String?): Boolean =
        arkNumber != null && carrierNumber != null && sameCaller(arkNumber, carrierNumber)

    private companion object {
        const val TAG = "ArkPhone"
    }
}
