package org.jarsi.arkphone

import org.jarsi.arkphone.diagnostics.*
import org.jarsi.arkphone.messaging.ScheduleEngine
import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.jarsi.arkphone.telecom.CallController
import org.jarsi.arkphone.backup.BackupRecoveryStartup
import org.jarsi.arkphone.data.BlockedNumbersMigration
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.looks.CallLookRepository
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.telecom.CallNotifications
import org.jarsi.arkphone.voip.VoipStartup
import java.util.Optional
import javax.inject.Inject

@HiltAndroidApp
class ArkPhoneApp : Application() {

    // Injected only to create the cache at process start: the in-call service
    // reads it synchronously the moment a call rings, and a cache created
    // lazily at that point would still hold defaults (voice-only rang the
    // ringtone because of exactly that).
    @Inject lateinit var settingsCache: SettingsCache

    @Inject lateinit var callNotifications: CallNotifications

    @Inject lateinit var blockedNumbersMigration: BlockedNumbersMigration

    @Inject lateinit var schedules: ScheduleEngine

    @Inject lateinit var backupRecovery: BackupRecoveryStartup
    @Inject lateinit var callLooks: CallLookRepository
    @Inject lateinit var calls: CallController

    @Inject @ApplicationScope lateinit var appScope: CoroutineScope

    @Inject lateinit var voipStartup: Optional<VoipStartup>

    override fun onCreate() {
        if (DIAG) installRecorder(this)
        val began = traceTime()
        super.onCreate()
        if (DIAG) record(E.app_injected) { since(began) }
        // Also done when a call arrives, but doing it at start means a channel
        // definition that changed in an update takes effect before the first
        // call rather than during it.
        callNotifications.ensureChannels()
        if (DIAG) record(E.app_channels) { since(began) }
        appScope.launch {
            val started = traceTime()
            if (DIAG) record(E.app_migration_start)
            blockedNumbersMigration.migrate()
            if (DIAG) record(E.app_migration_done) { since(started) }
        }
        // A restore the last process did not get to finish (its preferences
        // committed, its tables did not) is finished before any ARK call is
        // admitted under the restored identity.
        backupRecovery.onAppStart()
        appScope.launch {
            val started = traceTime()
            if (DIAG) record(E.app_schedule_start)
            schedules.reconcile()
            if (DIAG) record(E.app_schedule_done) { since(started) }
        }
        voipStartup.ifPresent(VoipStartup::onAppStart)
        appScope.launch {
            // Leave cold ring delivery alone, including calls still being admitted.
            delay(60_000)
            calls.calls.first { it.isEmpty() }
            try {
                callLooks.cleanUp()
            } catch (_: java.io.IOException) {
                // Keep the published generation and retry on the next start.
            }
        }
        if (DIAG) record(E.app_ready) { since(began) }
    }
}
