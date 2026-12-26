package org.jarsi.arkphone.telecom

import android.telecom.Call
import android.telecom.CallAudioState
import androidx.core.telecom.CallEndpointCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnswerOnSpeakerTest {
    private val ear = CallAudioState.ROUTE_EARPIECE
    private val local = ear or CallAudioState.ROUTE_SPEAKER
    private val requests = mutableListOf<Boolean>()
    private val controls = object : InCallAudioController {
        override fun applyMuted(muted: Boolean) = Unit
        override fun applyRoute(speaker: Boolean) { requests += speaker }
    }
    private var enabled = true
    private val controller = CallController({ enabled }, EmergencyNumbers { it == "112" }).apply {
        attachAudioController(AudioControllerOwner.CARRIER, controls)
    }

    private fun activate(call: FakeCallHandle) {
        call.telecomState = Call.STATE_ACTIVE
        controller.onCallChanged()
    }

    @Test fun activeAndLocalRoutesAreBothRequiredAndManualOffWins() {
        val call = FakeCallHandle()
        controller.onCallAdded(call)
        controller.carrierRoutes(ear, local)
        assertTrue(requests.isEmpty())
        activate(call)
        assertEquals(listOf(true), requests)
        controller.onAudioStateChanged(false, true)
        controller.toggleSpeaker()
        controller.onInCallUiVisibility(false)
        controller.onInCallUiVisibility(true)
        call.telecomState = Call.STATE_HOLDING
        controller.onCallChanged()
        activate(call)
        controller.carrierRoutes(ear, local)
        assertEquals(listOf(true, false), requests)
    }

    @Test fun missingThenLateRoutesAndNextCall() {
        repeat(2) { n ->
            val call = FakeCallHandle(id = n.toString())
            controller.onCallAdded(call)
            activate(call)
            assertEquals(n, requests.size)
            controller.carrierRoutes(ear, local)
            controller.carrierRoutes(ear, local)
            assertEquals(n + 1, requests.size)
            controller.onCallRemoved(call.id)
        }
    }

    @Test fun externalOrUnusableRouteIsAFinalVeto() {
        for ((current, mask) in listOf(
            ear to (local or CallAudioState.ROUTE_BLUETOOTH),
            ear to (local or CallAudioState.ROUTE_WIRED_HEADSET),
            ear to (local or 1024), 1024 to local, ear to ear,
            CallAudioState.ROUTE_SPEAKER to local,
        )) {
            val call = FakeCallHandle()
            controller.onCallAdded(call)
            controller.carrierRoutes(current, mask)
            activate(call)
            controller.carrierRoutes(ear, local)
            controller.onCallRemoved(call.id)
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun outgoingEmergencyAndDisabledAreExcluded() {
        for (call in listOf(FakeCallHandle(telecomState = Call.STATE_DIALING),
            FakeCallHandle(number = "112"), FakeCallHandle())) {
            enabled = call.number != "0401234567" || call.telecomState == Call.STATE_DIALING
            controller.onCallAdded(call)
            activate(call)
            controller.carrierRoutes(ear, local)
            controller.onCallRemoved(call.id)
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun otherCallAtAnswerEvenIfGoneBeforeActivation() {
        controller.onCallAdded(FakeCallHandle("other", telecomState = Call.STATE_HOLDING))
        val call = FakeCallHandle()
        controller.onCallAdded(call)
        controller.answer(call.id)
        controller.onCallRemoved("other")
        activate(call)
        controller.carrierRoutes(ear, local)
        assertTrue(requests.isEmpty())
    }

    @Test fun manualChoiceOrHoldBeforeLateRoutesCancelsTheMove() {
        repeat(2) {
            val call = FakeCallHandle()
            controller.onCallAdded(call)
            activate(call)
            if (it == 0) controller.toggleSpeaker() else {
                call.telecomState = Call.STATE_HOLDING
                controller.onCallChanged()
                activate(call)
            }
            controller.carrierRoutes(ear, local)
            controller.onCallRemoved(call.id)
        }
        assertEquals(listOf(true), requests)
    }

    @Test fun arkEndpointsArePerCallAndBluetoothBlocksTheMove() {
        val receiver = CallEndpointCompat.TYPE_EARPIECE
        val routes = listOf(receiver, CallEndpointCompat.TYPE_SPEAKER)
        for (n in 0..2) {
            val call = FakeCallHandle(n.toString(), viaArkCall = true)
            controller.onCallAdded(call)
            controller.attachAudioController(AudioControllerOwner.ARK, controls)
            call.telecomState = Call.STATE_CONNECTING
            controller.onCallChanged()
            if (n == 0) controller.arkRoutes(call.id, SpeakerRoutes.ark(receiver, routes))
            assertEquals(if (n == 0) 0 else 1, requests.size)
            activate(call)
            if (n == 1) controller.arkRoutes(call.id, SpeakerRoutes.ark(receiver, routes + CallEndpointCompat.TYPE_BLUETOOTH))
            controller.arkRoutes(call.id, SpeakerRoutes.ark(receiver, routes))
            controller.onCallRemoved(call.id)
            controller.detachAudioController(AudioControllerOwner.ARK)
        }
        assertEquals(listOf(true, true), requests)
    }

    @Test fun failedAutomaticRequestIsFinalEvenIfRoutesChangeAgain() {
        val call = FakeCallHandle()
        controller.attachAudioController(AudioControllerOwner.CARRIER, object : InCallAudioController {
            override fun applyMuted(muted: Boolean) = Unit
            override fun applyRoute(speaker: Boolean) {
                requests += speaker
                error("route withdrawn")
            }
        })
        controller.onCallAdded(call)
        controller.carrierRoutes(ear, local)
        activate(call)
        controller.carrierRoutes(ear, local)
        assertEquals(listOf(true), requests)
        assertTrue(!controller.audio.value.speakerOn)
    }

    @Test fun aHiddenCarrierCallerGetsOneRequestUnlessTelecomMarksAnEmergency() {
        for (marked in listOf(true, false)) {
            val call = FakeCallHandle(id = "hidden-$marked", number = null)
            controller.onCallAdded(object : CallHandle by call {
                override val emergencyCall = marked
            })
            controller.carrierRoutes(ear, local)
            activate(call)
            controller.carrierRoutes(ear, local)
            assertEquals(if (marked) emptyList() else listOf(true), requests)
            controller.onCallRemoved(call.id)
        }
    }
}
