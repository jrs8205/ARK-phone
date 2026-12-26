package org.jarsi.arkphone.telecom

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class CallActionReceiver : BroadcastReceiver() {

    @Inject lateinit var callController: CallController
    @Inject lateinit var callRouter: CallRouter
    @Inject lateinit var missedCallNotifier: MissedCallNotifier
    @Inject lateinit var blockedCallNotifier: BlockedCallNotifier

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            CallNotifications.ACTION_ANSWER -> {
                val id = intent.getStringExtra(CallNotifications.EXTRA_CALL_ID) ?: return
                val call = callController.calls.value.firstOrNull { it.id == id } ?: return
                if (!call.viaArkCall || context.canAnswerArkCall()) callController.answer(id)
            }
            CallNotifications.ACTION_HANG_UP -> {
                val id = intent.getStringExtra(CallNotifications.EXTRA_CALL_ID) ?: return
                callController.hangUpOngoing(id)
            }
            CallNotifications.ACTION_DECLINE -> {
                intent.getStringExtra(CallNotifications.EXTRA_CALL_ID)?.let(callController::reject)
            }
            MissedCallNotifier.ACTION_CALL_BACK -> {
                // goAsync keeps the process alive until the call-log write
                // lands; otherwise the calls stay new=1 and boot re-posts them.
                val pending = goAsync()
                missedCallNotifier.onCallLogSeen { pending.finish() }
                intent.getStringExtra(MissedCallNotifier.EXTRA_NUMBER)?.let { number ->
                    // Android 12+ blocks a receiver from launching the call
                    // screen (notification trampoline), so a linked number
                    // goes over the carrier here rather than headless VoIP.
                    callRouter.placeCall(number, viaInternetAllowed = false)
                }
            }
            MissedCallNotifier.ACTION_MISSED_DISMISSED -> {
                val pending = goAsync()
                missedCallNotifier.onCallLogSeen { pending.finish() }
            }
            BlockedCallNotifier.ACTION_BLOCKED_DISMISSED -> blockedCallNotifier.onSeen()
        }
    }
}
