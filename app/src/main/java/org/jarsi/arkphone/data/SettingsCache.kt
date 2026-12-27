package org.jarsi.arkphone.data

import org.jarsi.arkphone.diagnostics.*
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.jarsi.arkphone.data.model.Settings
import org.jarsi.arkphone.di.ApplicationScope
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Latest-settings holder for the call path. [current] is synchronous and holds
 * defaults until the first DataStore emission; [await] suspends until the real
 * value has loaded. The distinction matters on cold start: telecom starts the
 * process for an incoming call and rings it within the same main-thread burst,
 * before the first emission can ever be dispatched — a synchronous read there
 * is ALWAYS the default (that bug shipped in v1.3 as a loud "voice only").
 */
@Singleton
class SettingsCache @Inject constructor(
    settingsRepository: SettingsRepository,
    @ApplicationScope scope: CoroutineScope,
) {
    private val firstLoad = CompletableDeferred<Unit>()

    private val state = MutableStateFlow(Settings())

    init {
        scope.launch {
            settingsRepository.settings.collect { settings ->
                // Write BEFORE signaling: complete() resumes an await()er
                // undispatched on this very call stack, so the value must
                // already be readable — signaling from an upstream onEach
                // handed out the default (v1.4.1's loud "voice only").
                state.value = settings
                if (DIAG) record(E.settings_snapshot) {
                    choice(K.announce, settings.announceMode)
                    num(K.intervalSeconds, settings.announceIntervalSeconds)
                    flag(K.whatsApp, settings.announceWhatsApp)
                    flag(K.speaker, settings.answerOnSpeaker)
                    flag(K.ark, settings.arkInternetCallsEnabled)
                    flag(K.all, settings.blockAllCallers)
                    flag(K.hidden, settings.blockHiddenNumbers)
                    flag(K.unknown, settings.blockUnknownCallers)
                    flag(K.repeatAllowed, settings.allowRepeatCallers)
                    num(K.repeatMinutes, settings.repeatCallerWindowMinutes)
                    flag(K.favorites, settings.alwaysAllowFavorites)
                    flag(K.schedule, settings.blockingScheduleEnabled)
                    flag(K.simLimited, settings.blockingSimAccountId != null)
                    choice(K.action, settings.blockedCallAction)
                    num(K.prefixes, settings.blockedPrefixes.size)
                    num(K.allowed, settings.allowedNumbers.size)
                    num(K.blocked, settings.blockedNumbers.size)
                }
                if (!firstLoad.isCompleted) {
                    // No allowed numbers or prefixes in the log line — the
                    // whole data class would print them in plain text.
                    Log.i(
                        "ArkPhone",
                        "Settings first load: announce=${settings.announceMode}" +
                            " blockAll=${settings.blockAllCallers}" +
                            " hidden=${settings.blockHiddenNumbers}" +
                            " unknown=${settings.blockUnknownCallers}" +
                            " prefixes=${settings.blockedPrefixes.size}" +
                            " allowed=${settings.allowedNumbers.size}" +
                            " schedule=${settings.blockingScheduleEnabled}",
                    )
                    firstLoad.complete(Unit)
                }
            }
        }
    }

    val current: Settings get() = state.value

    /** False until the first DataStore emission; [current] is defaults then. */
    val ready: Boolean get() = firstLoad.isCompleted

    /** A cold start must not publish the enabled-by-default setting as the user's choice. */
    internal val loadedSettings = flow {
        firstLoad.await()
        emitAll(state)
    }

    suspend fun await(): Settings {
        firstLoad.await()
        return state.value
    }
}
