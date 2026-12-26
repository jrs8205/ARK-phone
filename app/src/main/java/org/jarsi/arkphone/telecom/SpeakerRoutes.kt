package org.jarsi.arkphone.telecom

import android.telecom.CallAudioState
import androidx.core.telecom.CallEndpointCompat

/** A positive allowlist also rejects future route types and streaming endpoints. */
data class SpeakerRoutes(val earpiece: Boolean, val speaker: Boolean, val canSwitch: Boolean) {
    companion object {
        fun carrier(route: Int, supported: Int): SpeakerRoutes {
            val ear = CallAudioState.ROUTE_EARPIECE
            val speaker = CallAudioState.ROUTE_SPEAKER
            return SpeakerRoutes(route == ear, route == speaker, route == ear && supported == (ear or speaker))
        }

        fun ark(current: Int, types: List<Int>): SpeakerRoutes {
            val ear = CallEndpointCompat.TYPE_EARPIECE
            val speaker = CallEndpointCompat.TYPE_SPEAKER
            return SpeakerRoutes(
                current == ear, current == speaker,
                current == ear && speaker in types && types.all { it == ear || it == speaker },
            )
        }
    }
}
