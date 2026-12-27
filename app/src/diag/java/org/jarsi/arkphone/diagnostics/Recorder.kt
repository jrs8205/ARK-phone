package org.jarsi.arkphone.diagnostics

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.*
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.jarsi.arkphone.BuildConfig

internal const val DIAG = true
private const val TAG = "ArkPhone"
private val sequence = AtomicLong()
@Volatile internal var writer: EventWriter? = null
    private set

internal fun Entry.encode() = line(sequence.incrementAndGet(), System.currentTimeMillis(),
    SystemClock.elapsedRealtime(), Process.myPid(), Process.myTid().toLong())

internal fun record(event: E, fields: Fields.() -> Unit = {}) {
    val sink = writer ?: return
    try {
        sink.offer(Entry(event).apply(fields).encode())
    } catch (_: Exception) {
        Log.w(TAG, "Cannot encode diagnostic event")
    }
}

private fun mirror(line: String) {
    // Split large crash stacks only at the logcat boundary.
    line.chunked(950).forEach { Log.i(TAG, it) }
}

@Synchronized
internal fun installRecorder(app: Application) {
    if (writer != null) return
    runCatching {
        val manager = app.getSystemService(ActivityManager::class.java)
        val start = if (Build.VERSION.SDK_INT >= 35) runCatching {
            manager.getHistoricalProcessStartReasons(8).firstOrNull { it.pid == Process.myPid() }
        }.getOrNull() else null
        val header = Entry(E.app_start).apply {
            metadata(Build.MODEL, Build.VERSION.RELEASE, BuildConfig.VERSION_NAME)
            num(K.versionCode, BuildConfig.VERSION_CODE)
            num(K.sdk, Build.VERSION.SDK_INT)
            num(K.startReason, if (Build.VERSION.SDK_INT >= 35) start?.reason ?: -1 else -1)
            num(K.startComponent, if (Build.VERSION.SDK_INT >= 36) start?.startComponent ?: -1 else -1)
            num(K.startElapsed, Process.getStartElapsedRealtime())
        }.encode()
        val sink = EventWriter(
            openJournal = {
                app.getExternalFilesDir(null)?.let { root ->
                    Journal(File(root, "diag"), File(app.noBackupFilesDir, "ark-marker"))
                }
            },
            header = header,
            mirror = ::mirror,
            onLoss = { count -> Entry(E.log_overflow).apply { num(K.count, count) }.encode() },
            failed = { Log.w(TAG, "Cannot write diagnostic event") },
            nowMs = SystemClock::elapsedRealtime,
        )
        writer = sink
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                runCatching {
                    sink.crash(Entry(E.app_crash).apply { failure(error, stack = true) }.encode())
                }
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            manager.getHistoricalProcessExitReasons(app.packageName, 0, 1).firstOrNull()?.let { exit ->
                record(E.app_previous_exit) {
                    num(K.previousPid, exit.pid)
                    num(K.exitReason, exit.reason)
                    num(K.exitStatus, exit.status)
                    num(K.exitTimeMs, exit.timestamp)
                }
            }
        }
        observeDevice(app)
    }.onFailure { Log.w(TAG, "Diagnostic startup incomplete") }
}

private fun NetworkCapabilities.fields() = NetworkFields(
    wifi = hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
    cellular = hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
    ethernet = hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
    vpn = hasTransport(NetworkCapabilities.TRANSPORT_VPN),
    validated = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
)

private fun Fields.network(state: NetworkFields?) {
    flag(K.available, state != null)
    if (state == null) return
    flag(K.wifi, state.wifi)
    flag(K.cellular, state.cellular)
    flag(K.ethernet, state.ethernet)
    flag(K.vpn, state.vpn)
    flag(K.validated, state.validated)
}

private lateinit var application: Application

internal fun deviceSnapshot() {
    checks.execute(::readDeviceSnapshot)
}

private fun readDeviceSnapshot() {
    record(E.device_snapshot) {
        val app = application
        val power = app.getSystemService(PowerManager::class.java)
        val notices = app.getSystemService(NotificationManager::class.java)
        val locks = app.getSystemService(KeyguardManager::class.java)
        val networks = app.getSystemService(ConnectivityManager::class.java)
        flag(K.interactive, power.isInteractive)
        flag(K.locked, locks.isKeyguardLocked)
        flag(K.deviceLocked, locks.isDeviceLocked)
        flag(K.idle, power.isDeviceIdleMode)
        num(K.dataSaver, networks.restrictBackgroundStatus)
        if (Build.VERSION.SDK_INT >= 28) {
            flag(K.restricted, app.getSystemService(ActivityManager::class.java).isBackgroundRestricted)
            num(K.standbyBucket, app.getSystemService(android.app.usage.UsageStatsManager::class.java).appStandbyBucket)
        }
        flag(K.powerSave, power.isPowerSaveMode)
        flag(K.exempt, power.isIgnoringBatteryOptimizations(app.packageName))
        flag(K.notifications, notices.areNotificationsEnabled())
        flag(K.fullScreenAccess, Build.VERSION.SDK_INT < 34 || notices.canUseFullScreenIntent())
        num(K.filter, notices.currentInterruptionFilter)
        network(networks.getNetworkCapabilities(networks.activeNetwork)?.fields())
    }
}

private fun observeDevice(app: Application) {
    application = app
    deviceSnapshot()
    app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        private fun note(event: E, activity: Activity) {
            record(event) { (this as Entry).component(activity.javaClass) }
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = note(E.activity_created, activity)
        override fun onActivityStarted(activity: Activity) = note(E.activity_started, activity)
        override fun onActivityResumed(activity: Activity) {
            note(E.activity_front, activity)
            deviceSnapshot()
        }
        override fun onActivityPaused(activity: Activity) = note(E.activity_back, activity)
        override fun onActivityStopped(activity: Activity) = note(E.activity_stopped, activity)
        override fun onActivityDestroyed(activity: Activity) = note(E.activity_destroyed, activity)
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    })
    val actions = mapOf(
        Intent.ACTION_SCREEN_OFF to E.device_screen_off,
        Intent.ACTION_SCREEN_ON to E.device_screen_on,
        Intent.ACTION_USER_PRESENT to E.device_unlocked,
        PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED to E.device_idle,
        PowerManager.ACTION_POWER_SAVE_MODE_CHANGED to E.device_saver,
        NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED to E.device_filter,
    )
    // System UI sends USER_PRESENT from another UID. Accept only these protected
    // system actions and never consume extras.
    ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            record(actions[intent.action] ?: return)
            deviceSnapshot()
        }
    }, IntentFilter().apply { actions.keys.forEach(::addAction) }, ContextCompat.RECEIVER_EXPORTED)
    app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
            private val changes = NetworkChanges<Network>()

            override fun onAvailable(network: Network) = record(E.device_network_gained)
            override fun onLosing(network: Network, maxMsToLive: Int) =
                record(E.device_network_losing) { num(K.remainingMs, maxMsToLive) }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
                record(E.device_network_blocked) { flag(K.blocked, blocked) }
            override fun onLost(network: Network) {
                changes.lost(network)
                record(E.device_network_lost)
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val fields = caps.fields()
                if (changes.changed(network, fields)) record(E.device_network_changed) { network(fields) }
            }
        },
    )
}

// A contact lookup can take seconds. Never make ringing wait for this observation.
private val checks = Executors.newSingleThreadExecutor()

internal fun observeFilter(id: String, number: String?) {
    if (Build.VERSION.SDK_INT < 33 || number.isNullOrBlank()) {
        record(E.ring_filter_unknown) { localId(id) }
        return
    }
    checks.execute {
        val start = traceTime()
        val verdict = runCatching {
            application.getSystemService(NotificationManager::class.java)
                .matchesCallFilter(Uri.fromParts("tel", number, null))
        }
        record(E.ring_filter_sample) {
            localId(id)
            flag(K.allowed, verdict.getOrNull())
            verdict.exceptionOrNull()?.let { failure(it) }
            since(start)
        }
    }
}

internal fun Fields.carrier(details: android.telecom.Call.Details?) {
    phone(details?.handle?.schemeSpecificPart)
    num(K.disconnect, details?.disconnectCause?.code)
    if (Build.VERSION.SDK_INT >= 34) {
        val key = android.telecom.Call.EXTRA_IS_SUPPRESSED_BY_DO_NOT_DISTURB
        flag(K.suppressed, details?.extras?.takeIf { it.containsKey(key) }?.getBoolean(key))
    }
}

internal fun observeSpeech(engine: android.speech.tts.TextToSpeech) {
    runCatching {
        engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(id: String?) = record(E.speech_started)
            override fun onDone(id: String?) = record(E.speech_done)
            override fun onStop(id: String?, interrupted: Boolean) =
                record(E.speech_stopped) { flag(K.interrupted, interrupted) }
            @Deprecated("Compatibility callback")
            override fun onError(id: String?) = record(E.speech_error)
            override fun onError(id: String?, code: Int) = record(E.speech_error) { num(K.code, code) }
        })
    }.onFailure { record(E.speech_error) { failure(it) } }
}
