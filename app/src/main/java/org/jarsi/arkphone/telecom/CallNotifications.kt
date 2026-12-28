package org.jarsi.arkphone.telecom

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Optional
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.AnnounceMode
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.ui.incall.InCallActivity
import org.jarsi.arkphone.util.preferSmallIcon
import org.jarsi.arkphone.voip.VoipCallGateway
import org.jarsi.arkphone.voip.VoipForegroundService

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
        const val CHANNEL_DISPLAY_CARRIER = "incoming_calls_carrier_display"
        const val CHANNEL_DISPLAY_ARK = "incoming_calls_ark_display"
        // Bumped ids: a channel's importance is fixed once created, and these
        // dropped from HIGH to DEFAULT to stop the ringing notification from
        // bannering answer/decline buttons over ARK-phone's own call screen.
        const val CHANNEL_INCOMING = "incoming_calls_v2"
        // Keep the existing ids and user choices. Android matches the caller URI.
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
        private const val FSI_COOLDOWN_MS = 2_100L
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
        notificationManager.createNotificationChannel(
            displayChannel(CHANNEL_DISPLAY_CARRIER, R.string.notification_channel_carrier_banner,
                NotificationManager.IMPORTANCE_HIGH),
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
        // Keep the voice-only channels for announced calls during a conversation.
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
        // Only builds that can receive ARK calls need these channels.
        // Leave existing sound, vibration and DND preferences alone.
        if (voipCallGateway.get().isPresent) {
            notificationManager.createNotificationChannel(
                displayChannel(CHANNEL_DISPLAY_ARK, R.string.notification_channel_ark_call_controls,
                    NotificationManager.IMPORTANCE_HIGH),
            )
            // Re-submit the user's channel with its localized name. Only a new
            // channel gets our HIGH importance (for full-screen calls) and defaults.
            fun arkRingChannel(id: String, nameRes: Int, withTone: Boolean) {
                val label = context.getString(nameRes)
                val existing = notificationManager.getNotificationChannel(id)
                val channel = existing?.apply { this.name = label }
                    ?: NotificationChannel(id, label, NotificationManager.IMPORTANCE_HIGH).apply {
                        if (withTone) setSound(ringtone, audioAttributes) else setSound(null, null)
                        enableVibration(true)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
                notificationManager.createNotificationChannel(channel)
            }
            arkRingChannel(CHANNEL_INCOMING_ARK, R.string.notification_channel_incoming_ark, withTone = true)
            arkRingChannel(CHANNEL_INCOMING_ARK_SILENT, R.string.notification_channel_incoming_ark_silent, withTone = false)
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

    internal fun showIncomingCall(
        info: CallInfo,
        announceMode: AnnounceMode = AnnounceMode.OFF,
        arkBanner: Boolean = false,
        waiting: Boolean = false,
        post: ((Notification) -> Unit)? = null,
    ): RingPlan? {
        if (info.status != CallStatus.RINGING) return null
        val audio = context.getSystemService(AudioManager::class.java)
        val filter = notificationManager.currentInterruptionFilter
        val audioMode = audio.mode
        val ringer = audio.ringerMode
        val ringVolume = audio.getStreamVolume(AudioManager.STREAM_RING)
        val plan = incomingRingPlan(
            filter, inConversation(audioMode), ringer, ringVolume, context.vibrateForCalls(), announceMode, waiting,
        )
        val high = !screenVisible && info.viaArkCall && (screenLockedOrOff() || arkBanner)
        val channel = incomingChannel(high, plan.silentRing, quiet = false, system = plan.system)
        if (DIAG) {
            record(E.ring_plan) {
                localId(info.id)
                phone(info.number)
                flag(K.ark, info.viaArkCall)
                ringDecision(filter, plan, channel)
                flag(K.high, high)
                flag(K.banner, arkBanner)
                flag(K.waiting, waiting)
                num(K.mode, audioMode)
                num(K.ringer, ringer)
                num(K.ringVolume, ringVolume)
                num(K.notificationVolume, audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION))
                val actual = notificationManager.getNotificationChannel(channel)
                num(K.importance, actual?.importance)
                flag(K.bypass, actual?.canBypassDnd())
                flag(K.channelSound, actual?.let { it.sound != null })
                flag(K.channelVibrate, actual?.shouldVibrate())
            }
            observeFilter(info.id, info.number)
        }
        // For ARK this is the service's phoneCall promotion. Neither the
        // standalone player nor the announcement may precede it.
        postRing(info, channel, quiet = false, system = plan.path != RingPath.APP, post = post ?: ::notify)
        player.start(info.id, plan)
        return plan
    }

    private var visibleId: String? = null
    private val lockUpdates = Handler(Looper.getMainLooper())
    private var screenVisible = false
    private var lockWatcher: RingWatcher? = null

    fun callScreenVisible(visible: Boolean) {
        if (DIAG) record(E.ring_screen) { flag(K.visible, visible) }
        if (screenVisible == visible) return
        screenVisible = visible
        lockWatcher?.run()
    }

    private fun stopWatching() {
        lockUpdates.removeCallbacksAndMessages(null)
        lockWatcher?.let(context::unregisterReceiver)
        lockWatcher = null
    }

    // One watcher for the single visible notification. The power-key silence
    // watch ends on silence, but the quiet Answer button still needs updates.
    private fun postRing(
        info: CallInfo,
        channel: String,
        quiet: Boolean,
        system: Boolean = false,
        post: (Notification) -> Unit = ::notify,
    ) {
        stopWatching()
        visibleId = info.id
        val watcher = RingWatcher(info, channel, quiet, system)
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // Only protected system broadcasts. Re-read state instead of trusting extras.
        ContextCompat.registerReceiver(context, watcher, filter, ContextCompat.RECEIVER_EXPORTED)
        lockWatcher = watcher
        post(watcher.initial())
    }

    private inner class RingWatcher(
        var info: CallInfo,
        val channel: String,
        val quiet: Boolean,
        val system: Boolean,
    ) : BroadcastReceiver(), Runnable {
        private var checksLeft = 0
        private var locked = screenLockedOrOff()
        private var visible = screenVisible
        private var retryAt = 0L
        private var shownChannel = channel
        private val canBanner get() = !system && !quiet && !screenVisible && !screenLockedOrOff()

        fun initial(): Notification {
            val first = buildIncomingCall(info, quiet = quiet, channel = channel)
            if (locked && first.fullScreenIntent != null) retryAt = SystemClock.uptimeMillis() + FSI_COOLDOWN_MS
            return first
        }

        override fun onReceive(context: Context, intent: Intent) {
            if (lockWatcher !== this) return
            checksLeft = if (intent.action == Intent.ACTION_SCREEN_OFF) 0 else UNLOCK_CHECKS
            run()
        }

        override fun run() {
            if (lockWatcher !== this) return
            lockUpdates.removeCallbacks(this)
            val next = screenLockedOrOff()
            if (next && checksLeft > 0) {
                checksLeft--
                lockUpdates.postDelayed(this, UNLOCK_CHECK_MS)
            }
            if (next == locked && visible == screenVisible) return
            val visibilityOnly = next == locked
            locked = next
            visible = screenVisible
            // Never interrupt an insistent system ringtone or the waiting cue.
            if (visibilityOnly && (quiet || (system && !visible))) return
            lockUpdates.removeCallbacks(recheck)
            if (canBanner) {
                banner()
                // SystemUI suppresses a heads-up shortly after a full-screen
                // launch. Retry once for this interval only, never on a timer loop.
                if (retryAt > SystemClock.uptimeMillis()) lockUpdates.postAtTime(recheck, retryAt)
            } else {
                val low = if (system || quiet) channel else CHANNEL_DISPLAY
                shownChannel = low
                notify(buildIncomingCall(info, quiet = quiet, update = true, channel = low))
            }
        }

        private val recheck = Runnable {
            if (lockWatcher === this && canBanner) banner()
        }

        private fun banner() {
            val high = if (info.viaArkCall) CHANNEL_DISPLAY_ARK else CHANNEL_DISPLAY_CARRIER
            shownChannel = high
            notify(buildIncomingCall(info, channel = high))
        }

        fun rename(name: String?) {
            info = info.copy(displayName = name)
            notify(buildIncomingCall(info, quiet = quiet, update = true, channel = shownChannel))
        }
    }

    /** A service promotion posts directly. Remember its owner for subsequent
     * name changes, including while an answered call is still connecting. */
    internal fun ongoingPromoted(id: String) {
        stopWatching()
        visibleId = id
    }

    internal fun updateArkName(info: CallInfo) {
        if (!info.viaArkCall || visibleId != info.id) return
        val watcher = lockWatcher
        if (watcher != null) watcher.rename(info.displayName)
        else notify(buildOngoingCall(if (info.status.isOffHook) info else info.copy(status = CallStatus.DIALING)))
    }

    private fun directAnswer(info: CallInfo) =
        screenLockedOrOff() && (!info.viaArkCall || context.canAnswerArkCall())

    private fun incomingChannel(high: Boolean, silentRing: Boolean, quiet: Boolean, system: Boolean) = when {
        quiet -> CHANNEL_INCOMING_SILENCED
        !system -> if (high) CHANNEL_DISPLAY_ARK else CHANNEL_DISPLAY
        high && silentRing -> CHANNEL_INCOMING_ARK_SILENT
        high -> CHANNEL_INCOMING_ARK
        silentRing -> CHANNEL_INCOMING_SILENT
        else -> CHANNEL_INCOMING
    }

    // CallStyle rejects a blank Person.name, including an empty saved nickname.
    private fun callerName(info: CallInfo) = info.displayName?.takeIf { it.isNotBlank() }
        ?: info.number?.takeIf { it.isNotBlank() }
        ?: context.getString(R.string.incall_unknown_caller)

    internal fun buildIncomingCall(
        info: CallInfo,
        silentRing: Boolean = false,
        quiet: Boolean = false,
        arkBanner: Boolean = false,
        direct: Boolean = directAnswer(info),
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
            .setName(callerName(info))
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
        val high = channel == CHANNEL_DISPLAY_ARK || channel == CHANNEL_DISPLAY_CARRIER ||
            channel == CHANNEL_INCOMING_ARK || channel == CHANNEL_INCOMING_ARK_SILENT
        val withFullScreenIntent = high && !quiet && !update && !screenVisible
        // Carrier calls have no foreground service. Only the banner with
        // its full-screen intent can use CallStyle, never the quiet return.
        val carrierBanner = channel == CHANNEL_DISPLAY_CARRIER && withFullScreenIntent
        val display = channel == CHANNEL_DISPLAY || channel == CHANNEL_DISPLAY_ARK ||
            channel == CHANNEL_DISPLAY_CARRIER
        val decline = callAction(info.id, ACTION_DECLINE)
        val answer = callAction(info.id, ACTION_ANSWER, activity = !direct, service = direct && info.viaArkCall)
        val incomingText = context.getString(
            if (info.viaArkCall) R.string.notification_incoming_ark_title else R.string.notification_incoming_title,
        )
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification_call)
            .preferSmallIcon()
            .setContentTitle(caller.name)
            .setContentText(incomingText)
            .apply {
                if (info.viaArkCall || carrierBanner) {
                    // Before Android 12, CallStyle reads the compat extras to choose its body text.
                    if (info.viaArkCall && Build.VERSION.SDK_INT < 31) {
                        extras.putCharSequence(NotificationCompat.EXTRA_TEXT, incomingText)
                    }
                    setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer))
                    if (info.viaArkCall) setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                } else {
                    addAction(R.drawable.ic_notification_call, context.getString(R.string.incall_decline), decline)
                    addAction(R.drawable.ic_notification_call, context.getString(R.string.incall_answer), answer)
                }
            }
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
                if (withFullScreenIntent) setFullScreenIntent(openCallScreen, true)
            }
            .build()
            .apply { if (!display && !quiet && !update) flags = flags or Notification.FLAG_INSISTENT }
            .also { notice ->
                if (DIAG) record(E.notification_incoming) {
                    localId(info.id)
                    channel(notice.channelId)
                    num(K.flags, notice.flags)
                    flag(K.update, update)
                    flag(K.quiet, quiet)
                    flag(K.fullScreen, withFullScreenIntent)
                }
            }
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
                    val hangUp = callAction(info.id, ACTION_HANG_UP)
                    if (info.viaArkCall) {
                        val person = Person.Builder()
                            .setName(callerName(info))
                            .build()
                        setStyle(NotificationCompat.CallStyle.forOngoingCall(person, hangUp))
                        setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                    } else {
                        addAction(R.drawable.ic_notification_call, context.getString(R.string.incall_end_call), hangUp)
                    }
                }
            }
            .build()
    }

    fun showOngoingCall(info: CallInfo) {
        if (DIAG) record(E.notification_ongoing) { localId(info.id) }
        player.stop()
        stopWatching()
        visibleId = info.id
        notify(buildOngoingCall(info))
    }

    /** When call waiting ends, keep the original call operable over the lock. */
    fun callEnded(id: String, calls: List<CallInfo>) {
        if (DIAG) record(E.ring_end) { localId(id) }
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
        if (DIAG) record(E.notification_call_cancel) { num(K.id, NOTIFICATION_ID) }
    }

    fun stopRinging(id: String) {
        if (DIAG) record(E.ring_stop) { localId(id) }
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
        if (DIAG) record(E.ring_silence) { localId(info.id) }
        player.stop(info.id)
        if (visibleId != null && visibleId != info.id) return
        clear()
        postRing(info, CHANNEL_INCOMING_SILENCED, quiet = true)
    }

    private fun callAction(id: String, action: String, activity: Boolean = false, service: Boolean = false): PendingIntent {
        // Extras alone do not distinguish PendingIntents. Both transports
        // allocate a fresh local UUID for each call, including repeat callers.
        val intent = when {
            activity -> InCallActivity.intent(context)
            service -> Intent(context, VoipForegroundService::class.java)
            else -> Intent(context, CallActionReceiver::class.java)
        }
        intent.setAction(action).setData(Uri.fromParts("ark-call", id, null)).putExtra(EXTRA_CALL_ID, id)
        if (service) return PendingIntent.getService(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return if (activity) PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        else PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun notify(notification: Notification) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) {
            if (DIAG) record(E.notification_call_disabled) { channel(notification.channelId) }
            return
        }
        try {
            @Suppress("MissingPermission")
            manager.notify(NOTIFICATION_ID, notification)
            if (DIAG) record(E.notification_call_post) {
                num(K.id, NOTIFICATION_ID)
                channel(notification.channelId)
                num(K.flags, notification.flags)
                localId(visibleId)
            }
        } catch (e: IllegalArgumentException) {
            // A late survivor update can race service removal. A standalone
            // CallStyle without an FGS or FSI is rejected by Android.
            if (DIAG) record(E.notification_call_error) { failure(e) }
            android.util.Log.w("ArkPhone", "Call notification update rejected", e)
        } catch (e: SecurityException) {
            if (DIAG) record(E.notification_call_error) { failure(e) }
            android.util.Log.w("ArkPhone", "Call notification access revoked", e)
        }
    }
}
