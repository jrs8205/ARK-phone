package org.jarsi.arkphone.voip.fcm

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.runBlocking
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.voip.VoipEngine
import org.jarsi.arkphone.voip.WAKE_HOLD_MS
import javax.inject.Inject

/**
 * The wake-up path. The push is data-only and carries
 * `{type:"incoming-call", caller:<code>}`, but `caller` names only the first
 * caller inside the worker's 10 s per-target cooldown — a second caller inside
 * that window produces no push at all. The payload is therefore a wake signal
 * and nothing more: who is actually calling comes from the buffered messages
 * the inbox flushes on connect.
 */
@AndroidEntryPoint
class ArkMessagingService : FirebaseMessagingService() {
    override fun onDestroy() {
        if (DIAG) record(E.service_push_destroyed)
        super.onDestroy()
    }

    override fun onCreate() {
        if (DIAG) record(E.service_push_created)
        super.onCreate()
    }

    @Inject lateinit var engine: VoipEngine

    @Inject lateinit var fcmRegistration: ArkFcmRegistration

    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["type"] != TYPE_INCOMING_CALL) return
        val began = android.os.SystemClock.elapsedRealtime()
        if (DIAG) {
            record(E.wake_push) {
                frameType(message.data["type"])
                peer(message.data["caller"])
                num(K.sentMs, message.sentTime)
                num(K.priority, message.priority)
                num(K.originalPriority, message.originalPriority)
                num(K.ttl, message.ttl)
                num(K.timeoutMs, WAKE_HOLD_MS)
            }
            deviceSnapshot()
        }
        Log.i(TAG, "Wake push received; connecting the inbox")
        // Blocking is the point: Firebase holds a wake lock and elevated
        // process priority only until this method returns, and a dozed phone
        // needs both through the connect, the flush drain and the ring.
        // Firebase's own budget for this callback is well past the cap here.
        runBlocking {
            val completed = engine.awaitWake(began)
            if (DIAG) {
                record(if (completed) E.wake_finished else E.wake_hold_timeout) { since(began) }
                deviceSnapshot()
            }
        }
        Log.i(TAG, "Wake handling finished")
    }

    override fun onNewToken(token: String) {
        // The registration retries and cancels superseded rotations; a bare
        // one-shot sync here once left the worker holding a dead token.
        if (DIAG) record(E.push_rotated)
        fcmRegistration.onNewToken(token)
    }

    private companion object {
        const val TAG = "ArkPhone"
        const val TYPE_INCOMING_CALL = "incoming-call"
    }
}
