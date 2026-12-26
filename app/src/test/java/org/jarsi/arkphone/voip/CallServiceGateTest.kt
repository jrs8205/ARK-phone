package org.jarsi.arkphone.voip

import org.junit.Assert.*
import org.junit.Test

class CallServiceGateTest {
    private val gate = CallServiceGate()
    private val results = mutableListOf<Boolean>()

    @Test fun restartedOrStaleServiceWithoutACallStopsWithoutTouchingTheMicrophone() {
        assertFalse(gate.deliver(null, false) { error("orphan start") })
        assertFalse(gate.deliver("old", true) { error("orphan start") })
        gate.request("new", false, {}, results::add)
        gate.stop()
        assertFalse(gate.deliver("new", false) { error("cancelled start") })
        assertTrue(results.isEmpty())
    }

    @Test fun ringingIsNotMicrophoneAccessAndARefusedUpgradeIsReportedOnce() {
        gate.request("call", false, {}, results::add)
        assertTrue(gate.deliver("call", false) {})
        gate.request("call", true, {}, results::add)
        assertTrue(gate.deliver("other", true) { error("stale") })
        assertTrue(gate.deliver("call", false) { error("wrong phase") })
        gate.deliver("call", true) { throw SecurityException("while in use") }
        gate.deliver("call", true) { error("duplicate") }
        assertEquals(listOf(true, false), results)
    }

    @Test fun launchRejectionAndPromotionRejectionBothFailClosed() {
        gate.request("a", true, { throw IllegalStateException("background") }, results::add)
        gate.request("b", false, {}, results::add)
        assertFalse(gate.deliver("b", false) { throw IllegalStateException("refused") })
        assertEquals(listOf(false, false), results)
    }
}
