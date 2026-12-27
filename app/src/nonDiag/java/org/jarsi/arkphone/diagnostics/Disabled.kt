@file:Suppress("UNUSED_PARAMETER", "NOTHING_TO_INLINE")

package org.jarsi.arkphone.diagnostics

import android.app.Application
import androidx.compose.runtime.Composable

internal const val DIAG = false
internal inline fun record(event: E, fields: Fields.() -> Unit = {}) = Unit
internal fun socketOpening(owner: Any, generation: Int) = Unit
internal fun clockResponse(response: okhttp3.Response) = Unit
internal fun observeSocket(delegate: okhttp3.WebSocketListener) = delegate
internal fun heartbeat(owner: Any, generation: Int, sent: Boolean?) = Unit
internal fun deviceSnapshot() = Unit
internal fun observeFilter(id: String, number: String?) = Unit
internal fun installRecorder(app: Application) = Unit
@Composable internal fun DiagnosticRows() = Unit
internal fun Fields.carrier(details: android.telecom.Call.Details?) = Unit
internal fun observeSpeech(engine: android.speech.tts.TextToSpeech) = Unit
internal fun heartbeatEnd(owner: Any, generation: Int) = Unit
