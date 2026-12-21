package org.jarsi.arkphone.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

class MessageTimesTest {
    private fun millis(utc: String) = Instant.parse(utc).toEpochMilli()
    private fun times(pattern: String) = MessageTimes(
        millis("2026-03-29T21:15:00Z"), ZoneId.of("Europe/Helsinki"), Locale.US,
        pattern, "d MMM", "d MMM yyyy",
    )

    @Test
    fun localMidnightAfterDstAndYearBoundaries() {
        val clock = times("HH.mm")
        assertEquals("00.00", clock.listLabel(millis("2026-03-29T21:00:00Z")))
        assertEquals("29 Mar", clock.listLabel(millis("2026-03-29T20:59:59Z")))
        assertEquals("1 Jan", clock.listLabel(millis("2025-12-31T22:00:00Z")))
        assertEquals("31 Dec 2025", clock.listLabel(millis("2025-12-31T21:59:59Z")))
    }

    @Test
    fun bubblesAlwaysUseTimeAndRespectBothClockFormats() {
        val older = millis("2025-12-31T12:32:00Z")
        assertEquals("14.32", times("HH.mm").time(older))
        assertEquals("2:32 PM", times("h:mm a").time(older))
        assertEquals("12:05 AM", times("h:mm a").listLabel(millis("2026-03-29T21:05:00Z")))
    }
}
