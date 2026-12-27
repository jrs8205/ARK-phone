package org.jarsi.arkphone.voip

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import dagger.hilt.android.AndroidEntryPoint
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.telecom.CallNotifications
import org.jarsi.arkphone.voip.telecom.CallControllerVoipCallUi
import javax.inject.Inject

/** Owns the phoneCall notification from the first ring. Adds microphone only for media. */
@AndroidEntryPoint
class VoipForegroundService : Service() {
    override fun onCreate() {
        if (DIAG) record(E.service_foreground_created)
        super.onCreate()
    }

    @Inject lateinit var ui: CallControllerVoipCallUi
    private var inCommunication = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(CallNotifications.EXTRA_CALL_ID)
        if (DIAG) record(E.service_command) {
            localId(id)
            num(K.startId, startId)
            flag(K.microphone, intent?.action == MEDIA)
        }
        val keep = ui.serviceCommand(id, intent?.action) { microphone, notification ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                if (microphone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(CallNotifications.NOTIFICATION_ID, notification, types)
            } else {
                startForeground(CallNotifications.NOTIFICATION_ID, notification)
            }
            if (DIAG) record(E.notification_foreground) {
                localId(id)
                flag(K.microphone, microphone)
                channel(notification.channelId)
                num(K.flags, notification.flags)
                num(K.id, CallNotifications.NOTIFICATION_ID)
            }
            if (microphone) {
                getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_COMMUNICATION
                inCommunication = true
            }
            android.util.Log.i("ArkPhone", "ARK service promoted microphone=$microphone")
        }
        if (DIAG) record(E.service_result) {
            localId(id)
            flag(K.keep, keep)
        }
        if (!keep) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (DIAG) record(E.service_foreground_destroyed)
        if (inCommunication) runCatching {
            getSystemService(AudioManager::class.java).mode = AudioManager.MODE_NORMAL
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val RING = "org.jarsi.arkphone.action.RING"
        const val MEDIA = "org.jarsi.arkphone.action.MEDIA"

        fun start(context: Context, id: String, microphone: Boolean) {
            // Already visible or delegated by Telecom. Use an ordinary service
            // start followed immediately by promotion. A stale delivery can
            // safely stop without a startForegroundService deadline.
            val intent = Intent(context, VoipForegroundService::class.java)
                .setAction(if (microphone) MEDIA else RING)
                .putExtra(CallNotifications.EXTRA_CALL_ID, id)
            if (DIAG) record(E.service_start) {
                localId(id)
                flag(K.microphone, microphone)
            }
            checkNotNull(context.startService(intent))
        }

        fun stop(context: Context) {
            if (DIAG) record(E.service_stop)
            context.stopService(Intent(context, VoipForegroundService::class.java))
        }
    }
}
