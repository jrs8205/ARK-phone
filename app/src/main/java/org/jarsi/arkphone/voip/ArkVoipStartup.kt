package org.jarsi.arkphone.voip

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.jarsi.arkphone.data.ArkIdentity
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.telecom.ProximityController

/**
 * Brings the VoIP engine up with the process: the FCM token is refreshed so
 * the worker can wake this device, the inbox socket opens as soon as the
 * device HAS an identity — at process start when already registered, or the
 * moment registration completes — and everything the flush reconciles into a
 * call is handed to the call coordinator.
 */
class ArkVoipStartup(
    private val engine: VoipEngine,
    private val onIncoming: (IncomingArkCall) -> Unit,
    private val fcmRefresh: () -> Unit,
    private val identities: Flow<ArkIdentity?>,
    private val scope: CoroutineScope,
    // Never read: requiring it is what makes the proximity screen-off EXIST
    // on this path — a self-managed ARK call binds no InCallService, so no
    // other production site creates the singleton (screen stayed lit at the
    // ear, field-hit 2026-08-10).
    @Suppress("UNUSED_PARAMETER") proximityController: ProximityController,
) : VoipStartup {

    private var started = false

    override fun onAppStart() {
        if (DIAG) record(E.engine_start) { flag(K.reused, started) }
        if (started) return
        started = true
        scope.launch { engine.incomingCalls.collect(onIncoming) }
        scope.launch {
            // Re-fires on registration (a device that registers mid-process
            // must open its inbox without waiting for a restart or a call) and
            // on a backup restore, which swaps the code in place: the old
            // client is dropped so the dial happens under the restored one.
            identities.distinctUntilChanged { a, b ->
                a?.code == b?.code && a?.deviceToken == b?.deviceToken
            }.collectLatest { identity ->
                val code = identity?.code
                // Whatever the client was dialled under is gone: a removed
                // identity must not keep its authenticated socket open.
                if (DIAG) record(E.engine_identity) {
                    peer(code)
                    flag(K.available, code != null)
                }
                engine.reconcileIdentity(identity)
                if (code != null) {
                    // Firebase is asked for a token only once an identity
                    // exists — the README promises no network use before
                    // that, and getToken() registers with Google regardless
                    // of the manifest auto-init flag. A token that arrived
                    // pre-registration is only pending; this refresh is what
                    // actually posts it to the worker.
                    fcmRefresh()
                    val job = if (DIAG) kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job] else null
                    if (DIAG) record(E.connect_startup) { ref(K.request, job) }
                    val connected = engine.connect()
                    Log.i(TAG, "ARK inbox connect=$connected")
                }
            }
        }
    }

    private companion object {
        const val TAG = "ArkPhone"
    }
}
