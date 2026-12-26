package org.jarsi.arkphone.telecom

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import org.jarsi.arkphone.R
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.ui.incall.InCallActivity
import org.jarsi.arkphone.util.preferSmallIcon
import org.jarsi.arkphone.voip.VoipCallGateway
import java.util.Optional
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

internal fun Context.canAnswerArkCall() =
    checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

@Singleton
class CallNotifications internal constructor(
    private val context: Context,
    private val player: IncomingRingPlayer,
    // Provider breaks the cycle: the VoIP side depends on this class for its
    // notifications, and this class only needs a build-variant yes/no.
    private val voipCallGateway: Provider<Optional<VoipCallGateway>>,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        @ApplicationScope scope: CoroutineScope,
        voipCallGateway: Provider<Optional<VoipCallGateway>>,
    ) : this(context, IncomingRingPlayer(AndroidRingOutput(context, scope)), voipCallGateway)

    companion object {
        const val CHANNEL_DISPLAY = "incoming_calls_display"
        const val CHANNEL_DISPLAY_ARK = "incoming_calls_ark_display"
        // Bumped ids: a channel's importance is fixed once created, and these
        // dropped from HIGH to DEFAULT to stop the ringing notification from
        // bannering answer/decline buttons over ARK-phone's own call screen.
        const val CHANNEL_INCOMING = "incoming_calls_v2"
        // Keep the existing channels and the user's choices for DND. Whether
        // bypass is granted is up to Android. The caller URI still matters.
        const val CHANNEL_INCOMING_ARK = "incoming_calls_ark_v2"
        const val CHANNEL_INCOMING_ARK_SILENT = "incoming_calls_ark_silent_v2"
        const val CHANNEL_INCOMING_SILENT = "incoming_calls_silent_v2"
        private val REPLACED_CHANNELS = listOf(
            "ongoing_calls",
            "incoming_calls",
            "incoming_calls_silent",
            "incoming_calls_ark",
            "incoming_calls_ark_silent",
            // The VoIP service's own channel: a release installed over the
            // beta has no debug-only service left to delete it.
            "voip_calls",
        )
        const val CHANNEL_INCOMING_SILENCED = "incoming_calls_silenced"
        const val CHANNEL_ONGOING = "ongoing_calls_v2"
        const val NOTIFICATION_ID = 1
        const val ACTION_ANSWER = "org.jarsi.arkphone.action.ANSWER"
        const val ACTION_HANG_UP = "org.jarsi.arkphone.action.HANG_UP"
        const val ACTION_DECLINE = "org.jarsi.arkphone.action.DECLINE"
        const val EXTRA_CALL_ID = "org.jarsi.arkphone.extra.CALL_ID"
        private const val UNLOCK_CHECK_MS = 100L
        private const val UNLOCK_CHECKS = 20
    }

    private val notificationManager =
        context.getSystemService(NotificationManager::class.java)

    /** False when the user has turned off notifications or an incoming-call
     *  channel: the incoming notification (and its full-screen intent) would
     *  never appear, so the call UI must be launched directly instead. */
    fun incomingNotificationsUsable(): Boolean {
        val manager = notificationManager ?: return false
        if (!manager.areNotificationsEnabled()) return false
        return listOf(CHANNEL_INCOMING, CHANNEL_INCOMING_SILENT, CHANNEL_DISPLAY).all { id ->
            manager.getNotificationChannel(id)?.importance != NotificationManager.IMPORTANCE_NONE
        }
    }

    private fun screenLockedOrOff(): Boolean {
        val interactive =
            context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
        val keyguardLocked =
            context.getSystemService(android.app.KeyguardManager::class.java)
                ?.isKeyguardLocked == true
        return !interactive || keyguardLocked
    }

    /**
     * API 34+ gates full-screen intents behind a special app op that a
     * sideloaded build starts WITHOUT. When this is false, the ARK incoming
     * notification still shows, but a locked screen will not light up — the
     * settings screen points the user at the grant.
     */
    fun canUseFullScreenIntent(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return true
        }
        return notificationManager?.canUseFullScreenIntent() != false
    }

    fun ensureChannels() {
        // Silence the channel itself. A silent notification flag or suppressive
        // group behavior would also suppress the ARK banner and full-screen intent.
        fun displayChannel(id: String, name: Int, importance: Int) =
            NotificationChannel(id, context.getString(name), importance).apply {
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        notificationManager.createNotificationChannel(
            displayChannel(CHANNEL_DISPLAY, R.string.notification_channel_call_controls,
                NotificationManager.IMPORTANCE_DEFAULT),
        )
        val ringtone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val incoming = NotificationChannel(
            CHANNEL_INCOMING,
            context.getString(R.string.notification_channel_incoming),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(ringtone, audioAttributes)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        // ARK internet calls ring from a background process, where launching
        // the call screen directly is blocked — their notification carries a
        // full-screen intent instead, and that fires only from a HIGH channel.
        val incomingArk = NotificationChannel(
            CHANNEL_INCOMING_ARK,
            context.getString(R.string.notification_channel_incoming_ark),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            setSound(ringtone, audioAttributes)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            // Keep the existing request. Android may decline the bypass.
            setBypassDnd(true)
        }
        // Voice only on the system path still needs vibration.
        val incomingSilent = NotificationChannel(
            CHANNEL_INCOMING_SILENT,
            context.getString(R.string.notification_channel_incoming_silent),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(null, null)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val ongoing = NotificationChannel(
            CHANNEL_ONGOING,
            context.getString(R.string.notification_channel_ongoing),
            // Android 17 filters LOW rows out of the keyguard even with PUBLIC visibility.
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(incoming)
        // The ARK channels belong only to builds that can receive ARK calls;
        // a release install must neither show nor keep them in settings. The
        // silent variant exists because a voice-only ring still needs HIGH
        // importance for the full-screen intent on a locked screen — just
        // without the channel ringtone under the announcement.
        if (voipCallGateway.get().isPresent) {
            notificationManager.createNotificationChannel(
                displayChannel(CHANNEL_DISPLAY_ARK, R.string.notification_channel_ark_call_controls,
                    NotificationManager.IMPORTANCE_HIGH),
            )
            notificationManager.createNotificationChannel(incomingArk)
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_INCOMING_ARK_SILENT,
                    context.getString(R.string.notification_channel_incoming_ark_silent),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    setSound(null, null)
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setBypassDnd(true)
                },
            )
        } else {
            notificationManager.deleteNotificationChannel(CHANNEL_DISPLAY_ARK)
            notificationManager.deleteNotificationChannel(CHANNEL_INCOMING_ARK)
            notificationManager.deleteNotificationChannel(CHANNEL_INCOMING_ARK_SILENT)
        }
        // User-silenced ring: DEFAULT importance so the re-posted notification
        // stays in the status bar instead of heads-upping over the call screen.
        val incomingSilenced = NotificationChannel(
            CHANNEL_INCOMING_SILENCED,
            context.getString(R.string.notification_channel_incoming_silenced),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(null, null)
        }
        notificationManager.createNotificationChannel(incomingSilent)
        notificationManager.createNotificationChannel(incomingSilenced)
        notificationManager.createNotificationChannel(ongoing)
        REPLACED_CHANNELS.forEach(notificationManager::deleteNotificationChannel)
    }

    fun showIncomingCall(
        info: CallInfo,
        silentRing: Boolean = false,
        arkBanner: Boolean = false,
        waiting: Boolean = false,
    ) {
        if (info.status != CallStatus.RINGING) return
        val audio = context.getSystemService(AudioManager::class.java)
        val plan = incomingRingPlan(
            notificationManager.currentInterruptionFilter,
            audio.inConversation(),
            audio.ringerMode,
            audio.getStreamVolume(AudioManager.STREAM_RING),
            context.vibrateForCalls(),
            silentRing,
            waiting,
        )
        val high = info.viaArkCall && (screenLockedOrOff() || arkBanner)
        val channel = incomingChannel(high, silentRing, quiet = false, system = plan.system)
        player.start(info.id, plan)
        postRing(info, channel, quiet = false)
    }

    private var visibleId: String? = null
    private var lockWatcher: BroadcastReceiver? = null
    private val lockUpdates = Handler(Looper.getMainLooper())

    private fun stopWatching() {
        lockUpdates.removeCallbacksAndMessages(null)
        lockWatcher?.let(context::unregisterReceiver)
        lockWatcher = null
    }

    // One watcher for the single visible notification. The power-key silence
    // watch ends on silence, but the quiet Answer button still needs updates.
    private fun postRing(info: CallInfo, channel: String, quiet: Boolean) {
        stopWatching()
        visibleId = info.id
        var broadcast = broadcastAnswer(info)
        val watcher = object : BroadcastReceiver(), Runnable {
            private var checksLeft = 0

            override fun onReceive(context: Context, intent: Intent) {
                if (lockWatcher !== this) return
                lockUpdates.removeCallbacks(this)
                checksLeft = if (intent.action == Intent.ACTION_SCREEN_OFF) 0 else UNLOCK_CHECKS
                run()
            }

            override fun run() {
                if (lockWatcher !== this) return
                val next = broadcastAnswer(info)
                // USER_PRESENT can precede the keyguard state change. Keep the
                // broadcast until the phone actually reports awake and unlocked.
                if (next && checksLeft > 0) {
                    checksLeft--
                    lockUpdates.postDelayed(this, UNLOCK_CHECK_MS)
                }
                if (next == broadcast) return
                broadcast = next
                notify(buildIncomingCall(info, quiet = quiet, broadcast = next, update = true, channel = channel))
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // System UI can send USER_PRESENT from a different UID. Keep this exported
        // receiver limited to protected broadcasts that ordinary apps cannot send.
        ContextCompat.registerReceiver(context, watcher, filter, ContextCompat.RECEIVER_EXPORTED)
        lockWatcher = watcher
        notify(buildIncomingCall(info, quiet = quiet, broadcast = broadcast, channel = channel))
    }

    private fun broadcastAnswer(info: CallInfo) =
        screenLockedOrOff() && (!info.viaArkCall || context.canAnswerArkCall())

    private fun incomingChannel(high: Boolean, silentRing: Boolean, quiet: Boolean, system: Boolean) = when {
        quiet -> CHANNEL_INCOMING_SILENCED
        !system -> if (high) CHANNEL_DISPLAY_ARK else CHANNEL_DISPLAY
        high && silentRing -> CHANNEL_INCOMING_ARK_SILENT
        high -> CHANNEL_INCOMING_ARK
        silentRing -> CHANNEL_INCOMING_SILENT
        else -> CHANNEL_INCOMING
    }

    internal fun buildIncomingCall(
        info: CallInfo,
        silentRing: Boolean = false,
        quiet: Boolean = false,
        arkBanner: Boolean = false,
        broadcast: Boolean = broadcastAnswer(info),
        update: Boolean = false,
        channel: String = incomingChannel(info.viaArkCall && (screenLockedOrOff() || arkBanner),
            silentRing, quiet, system = true),
    ): Notification {
        val openCallScreen = PendingIntent.getActivity(
            context, 0, InCallActivity.intent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // The tel: URI is what Do Not Disturb matches its "calls from
        // starred contacts / contacts" rule against; without it an ARK ring
        // from a starred contact stayed silent while the same person's
        // carrier call rang (8a, 2026-10-07).
        val caller = Person.Builder()
            .setName(info.displayName ?: info.number ?: context.getString(R.string.incall_unknown_caller))
            .setImportant(true)
            .apply { info.number?.let { setUri("tel:$it") } }
            .build()
        // The HIGH channel and its full-screen intent exist for the rings
        // where the call screen cannot open itself: a locked or dark screen
        // (the intent lights it) and — [arkBanner] — an awake screen with the
        // app in the background, where activity launches are blocked and the
        // heads-up banner IS the answer surface. With the app in the
        // foreground the call screen opens, and the same channel would stack
        // a second set of answer/decline buttons over it (field-hits
        // 2026-08-09 17:09 and 17:57).
        val arkHighRing = channel == CHANNEL_DISPLAY_ARK ||
            channel == CHANNEL_INCOMING_ARK || channel == CHANNEL_INCOMING_ARK_SILENT
        val display = channel == CHANNEL_DISPLAY || channel == CHANNEL_DISPLAY_ARK
        // No CallStyle, and for carrier calls no full-screen intent either:
        // ARK-phone opens its own call screen for every ringing carrier call,
        // and either would make the system banner a second set of
        // answer/decline buttons over it. A locked-screen ARK internet call
        // is the exception — it rings from a background process where
        // launching the screen is blocked, so its notification carries the
        // full-screen intent that IS the platform's way to ring a locked
        // phone.
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification_call)
            .preferSmallIcon()
            .setContentTitle(caller.name)
            .setContentText(context.getString(R.string.notification_incoming_title))
            .addAction(R.drawable.ic_notification_call, context.getString(R.string.incall_decline),
                callAction(info.id, ACTION_DECLINE))
            .addAction(R.drawable.ic_notification_call, context.getString(R.string.incall_answer),
                callAction(info.id, ACTION_ANSWER, activity = !broadcast))
            .setOnlyAlertOnce(update || quiet)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .addPerson(caller)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(openCallScreen)
            .apply {
                // If the user added effects to a controls-only channel, silence
                // this instance rather than double-ring or undo a manual silence.
                if (display || quiet) {
                    val actual = notificationManager.getNotificationChannel(channel)
                    if (actual != null && (actual.sound != null || actual.shouldVibrate())) setSilent(true)
                }
                if (arkHighRing && !quiet && !update) setFullScreenIntent(openCallScreen, true)
            }
            .build()
            .apply { if (!display && !quiet && !update) flags = flags or Notification.FLAG_INSISTENT }
    }

    /**
     * The one ongoing-call notification. The ARK foreground service posts the
     * SAME notification under the SAME id as its mandatory foreground notice,
     * so an ARK call shows exactly one entry — two side-by-side entries left
     * the user guessing which one returns to the call (2026-08-09 20:19).
     */
    fun buildOngoingCall(info: CallInfo?): Notification {
        val content = PendingIntent.getActivity(
            context, 0, InCallActivity.intent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_notification_call)
            .preferSmallIcon()
            .setContentTitle(context.getString(R.string.notification_ongoing_title))
            .setContentText(
                info?.displayName ?: info?.number
                    ?: context.getString(R.string.incall_unknown_caller),
            )
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(content)
            .setOnlyAlertOnce(true)
            .apply {
                if (info != null && info.status.isOffHook) {
                    addAction(R.drawable.ic_notification_call, context.getString(R.string.incall_end_call),
                        callAction(info.id, ACTION_HANG_UP))
                }
            }
            .build()
    }

    fun showOngoingCall(info: CallInfo) {
        player.stop()
        stopWatching()
        visibleId = info.id
        notify(buildOngoingCall(info))
    }

    /** When call waiting ends, keep the original call operable over the lock. */
    fun callEnded(id: String, calls: List<CallInfo>) {
        player.stop(id)
        if (visibleId != null && visibleId != id) return
        val remaining = calls.filter { it.id != id && it.status.isOffHook }
        val survivor = remaining.firstOrNull { it.status == CallStatus.ACTIVE } ?: remaining.firstOrNull()
        if (survivor == null) clear() else showOngoingCall(survivor)
    }

    fun clear() {
        player.stop()
        visibleId = null
        stopWatching()
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    fun stopRinging(id: String) {
        player.stop(id)
        if (visibleId == id && lockWatcher != null) {
            runCatching { clear() }
                .onFailure { android.util.Log.e("ArkPhone", "Cannot retire ring notification", it) }
        }
    }

    /** Re-posts the ringing notification quietly: the insistent ringtone dies
     *  with the cancel, and the DEFAULT-importance re-post stays in the status
     *  bar instead of heads-upping duplicate buttons over the call screen. */
    fun silenceRinging(info: CallInfo) {
        player.stop(info.id)
        if (visibleId != null && visibleId != info.id) return
        clear()
        postRing(info, CHANNEL_INCOMING_SILENCED, quiet = true)
    }

    private fun callAction(id: String, action: String, activity: Boolean = false): PendingIntent {
        // Extras alone do not distinguish PendingIntents. Both transports
        // allocate a fresh local UUID for each call, including repeat callers.
        val intent = if (activity) InCallActivity.intent(context) else Intent(context, CallActionReceiver::class.java)
        intent.setAction(action).setData(Uri.fromParts("ark-call", id, null)).putExtra(EXTRA_CALL_ID, id)
        return if (activity) PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        else PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun notify(notification: Notification) {
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            @Suppress("MissingPermission")
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }
}
