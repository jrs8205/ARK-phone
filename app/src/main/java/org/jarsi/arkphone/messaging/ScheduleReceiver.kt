package org.jarsi.arkphone.messaging

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jarsi.arkphone.data.ScheduledSms
import org.jarsi.arkphone.di.ApplicationScope

/** Private receiver. Only opaque row identity and revision travel in the intent. */
@AndroidEntryPoint
class ScheduleReceiver : BroadcastReceiver() {
    @Inject lateinit var engine: ScheduleEngine
    @Inject @ApplicationScope lateinit var scope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        val ok = resultCode == Activity.RESULT_OK
        val pending = goAsync()
        scope.launch {
            try {
                val path = intent.data?.pathSegments.orEmpty()
                val id = path.getOrNull(0)
                val revision = path.getOrNull(1)?.toLongOrNull()
                when (intent.action) {
                    REPORT -> if (id != null && revision != null) {
                        val provider = path.getOrNull(2)?.toLongOrNull() ?: return@launch
                        val part = path.getOrNull(3)?.toIntOrNull() ?: return@launch
                        engine.part(id, revision, provider, part, ok)
                    }
                    SEND -> if (id != null && revision != null) engine.sendNow(id, revision)
                    CANCEL -> if (id != null && revision != null) engine.cancel(id, revision)
                    WAKE, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                    Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
                    AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> engine.reconcile()
                }
            } finally {
                pending?.finish()
            }
        }
    }

    companion object {
        const val WAKE = "org.jarsi.arkphone.SCHEDULE_WAKE"
        const val SEND = "org.jarsi.arkphone.SCHEDULE_SEND"
        const val CANCEL = "org.jarsi.arkphone.SCHEDULE_CANCEL"
        private const val REPORT = "org.jarsi.arkphone.SCHEDULE_REPORT"

        fun action(context: Context, row: ScheduledSms, action: String, suffix: String = ""): PendingIntent {
            val data = "arkphone://scheduled/${row.id}/${row.revision}$suffix".toUri()
            return PendingIntent.getBroadcast(
                context, 0, Intent(action, data, context, ScheduleReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        fun report(context: Context, row: ScheduledSms, provider: Long, part: Int) =
            action(context, row, REPORT, "/$provider/$part")
    }
}
