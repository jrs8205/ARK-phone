package org.jarsi.arkphone.diagnostics

import android.app.NotificationManager
import android.media.AudioManager
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.serialization.json.*
import org.jarsi.arkphone.data.model.AnnounceMode
import org.jarsi.arkphone.telecom.incomingRingPlan
import org.jarsi.arkphone.voip.SignalingMessage
import org.jarsi.arkphone.voip.VoipCallState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticLogTest {
    @get:Rule val folder = TemporaryFolder()
    private val header = Entry(E.app_start).apply {
        metadata("model", "17", "1.31-diag")
        num(K.startElapsed, 456L)
    }.line(1, 123, 457, 23, 8)
    private val dir get() = File(folder.root, "diag")
    private val counter get() = File(folder.root, "counter")
    private fun files() = dir.listFiles()!!.filter { it.extension == "jsonl" }

    @Test fun disabledDoesNotEvaluateArgumentsOrCreateFiles() {
        var evaluated = false
        if (DIAG) record(E.app_start) { evaluated = true }
        record(E.app_start) { evaluated = true }
        assertFalse(evaluated)
        assertFalse(dir.exists())
    }

    @Test fun ringPlanRecordsTheRequestedModeAndTheActualDecisionSeparately() {
        val filter = NotificationManager.INTERRUPTION_FILTER_PRIORITY
        val plan = incomingRingPlan(filter, false, AudioManager.RINGER_MODE_NORMAL, 5, true, AnnounceMode.VOICE_ONLY)
        val line = Entry(E.ring_plan).apply {
            ringDecision(filter, plan, "incoming_calls_ark_v2")
        }.line(1, 123, 14, 23, 8)
        val row = Json.parseToJsonElement(line).jsonObject
        assertEquals(filter, row.getValue("filter").jsonPrimitive.int)
        assertEquals("VOICE_ONLY", row.getValue("announce").jsonPrimitive.content)
        assertEquals("SYSTEM", row.getValue("path").jsonPrimitive.content)
        assertEquals("incoming_calls_ark_v2", row.getValue("channel").jsonPrimitive.content)
        assertTrue(row.getValue("system").jsonPrimitive.boolean)
        for (key in listOf("willSpeak", "silent", "sound", "vibrate")) {
            assertFalse(key, row.getValue(key).jsonPrimitive.boolean)
        }
    }

    @Test fun reachReplyRecordsTheBudgetFlagWithoutCopyingOtherFields() {
        val frame = SignalingMessage(type = "reach-reply", payload = buildJsonObject {
            put("online", false)
            put("limited", true)
            put("unknown", "PRIVATE")
        })
        val line = Entry(E.reach_reply).apply { frame(frame) }.line(1, 123, 14, 23, 8)
        val row = Json.parseToJsonElement(line).jsonObject
        assertTrue(row.getValue("limited").jsonPrimitive.boolean)
        assertFalse(row.getValue("online").jsonPrimitive.boolean)
        assertFalse(row.containsKey("waking"))
        assertFalse(line.contains("PRIVATE"))
    }

    @Test fun sensitiveFieldsNeverReachEitherSink() {
        val secret = "PRIVATE-NAME and message +358401234567, v=0 candidate:192.0.2.1 token=TOKEN"
        val entry = Entry(E.socket_receive).apply {
            phone("+358 40 123 4567")
            peer("ARK-ABCD-EFGH")
            callId(secret)
            localId(secret)
            reason(secret)
            frameType(secret)
            channel(secret)
            failure(IllegalStateException(secret), stack = true)
        }
        val text = entry.line(1, 123, 14, 23, 8)
        val row = Json.parseToJsonElement(text).jsonObject
        assertEquals("567", row.getValue("lastDigits").jsonPrimitive.content)
        assertTrue(text.contains("ARK-ABCD-EFGH"))
        assertTrue(text.contains("IllegalStateException"))
        assertTrue(text.contains("DiagnosticLogTest"))
        for (value in listOf("PRIVATE", "message", "35840", "v=0", "candidate:", "192.0", "TOKEN")) {
            assertFalse(value, text.contains(value))
        }
        val short = Entry(E.socket_receive).apply { phone("112"); peer(secret) }.line(1, 0, 0, 0, 0)
        assertFalse(short.contains("112"))
        assertFalse(short.contains("PRIVATE"))
    }

    @Test fun limitRotationRecoveryAndMarkerSequence() {
        val store = Journal(dir, counter, limit = 130)
        assertEquals(1L, store.reserveMarker())
        repeat(200) { store.append("""{"test":"äääää","sequence":$it}""") }
        store.close()
        assertEquals(6, files().size)
        assertTrue(files().all { it.length() <= 130 })
        val active = File(dir, "events-0.jsonl")
        active.appendText("{")
        Journal(dir, counter, limit = 130).use {
            assertEquals(2L, it.reserveMarker())
            it.append("""{"recovered":true}""")
            it.sync()
            files().forEach { file -> file.readLines().forEach { line -> Json.parseToJsonElement(line) } }
            assertTrue(active.readText().endsWith("""{"recovered":true}""" + "\n"))
            val archive = File(folder.root, "log.zip")
            File(dir, "private.txt").writeText("secret")
            writeArchive(it.snapshot(), archive)
            ZipFile(archive).use { zip ->
                assertEquals(files().size, zip.size())
                assertNull(zip.getEntry("private.txt"))
            }
            it.clear()
            assertTrue(files().isEmpty())
            assertEquals(3L, it.reserveMarker())
        }
    }

    @Test fun liveWriterSyncsBeforeShutdownAndCrashWaitsForDisk() {
        val synced = CountDownLatch(1)
        val mirror = mutableListOf<String>()
        val writer = EventWriter({ Journal(dir, counter) }, header, { mirror += it }, { synced.countDown() })
        try {
            writer.offer("""{"seq":1}""")
            assertTrue(synced.await(1, TimeUnit.SECONDS))
            assertEquals(listOf(header, """{"seq":1}"""), files().single().readLines())
            writer.crash("""{"seq":2}""")
            assertEquals(listOf(header, """{"seq":1}""", """{"seq":2}"""), files().single().readLines())
            assertEquals(files().single().readLines(), mirror)
        } finally {
            writer.close()
        }
    }

    @Test fun actualWireAndRingingStateAreProjectedWithoutContent() {
        val secret = "PRIVATE-NAME body +358401234567, v=0 candidate:192.0.2.1 token=TOKEN"
        val id = "8421d091-ddfd-4aa3-94fc-284045ca3333"
        val payload = buildJsonObject {
            for (key in listOf("message", "candidate", "sdp", "reason", "token", "name")) put(key, secret)
            put("callId", id)
        }
        val mirror = mutableListOf<String>()
        EventWriter({ Journal(dir, counter) }, header, { mirror += it }).use { writer ->
            for (type in listOf("call-offer", "ice-candidate", "call-end", secret)) {
                writer.offer(Entry(E.socket_receive).apply {
                    frame(SignalingMessage(type, from = "ARK-ABCD-EFGH", payload = payload))
                    callState(VoipCallState.Ringing(secret))
                }.line(1, 0, 0, 1, 2))
            }
        }
        assertEquals(5, mirror.size)
        assertEquals(header, mirror.first())
        assertEquals(files().single().readLines(), mirror)
        mirror.drop(1).forEach {
            assertTrue(it.contains(id))
            assertTrue(it.contains("RINGING"))
            assertTrue(it.contains("ARK-ABCD-EFGH"))
            for (value in listOf("PRIVATE", "body", "35840", "v=0", "candidate:", "192.0", "TOKEN")) {
                assertFalse(value, it.contains(value))
            }
        }
    }

    @Test fun missedOrInvalidValuesCannotForgeClockOrCrashFields() {
        val error = IllegalArgumentException("SECRET")
        error.stackTrace = arrayOf(
            StackTraceElement("java.fake\nSECRET", "run", "SECRET", 10),
            StackTraceElement("org.jarsi.arkphone.App", "run\nSECRET", "SECRET", 11),
            StackTraceElement("org.jarsi.arkphone.App", "start", "SECRET", 12),
        )
        val line = Entry(E.app_crash).apply {
            failure(error, stack = true)
            connection("not-a-uuid-SECRET")
            peer("ARK-ABCD-EFGH\nSECRET")
        }.line(1, 0, 7, 42, 3)
        assertFalse(line.contains("SECRET"))
        val row = Json.parseToJsonElement(line).jsonObject
        assertEquals("1970-01-01T00:00:00.000Z", row.getValue("utc").jsonPrimitive.content)
        assertTrue(row.getValue("stack").jsonPrimitive.content.contains("App.start:12"))
        assertNull(row["peer"])
        assertNull(row["connectionId"])
    }

    @Test fun markerIsOnDiskBeforeItsNumberIsReportedAndClearDoesNotReuseIt() {
        repeat(2) { iteration ->
            EventWriter({ Journal(dir, counter) }, header, {}).use { writer ->
                val n = writer.mark { next ->
                    Entry(E.log_marker).apply { num(K.marker, next) }.line(1, 0, 0, 1, 2)
                }
                assertEquals(iteration + 1L, n)
                val latest = Json.parseToJsonElement(files().single().readLines().last()).jsonObject
                assertEquals(n, latest.getValue("marker").jsonPrimitive.long)
                writer.clearLog()
                assertEquals(listOf(header), files().single().readLines())
            }
        }
    }

    @Test fun minifiedFramesWithDigitsRemainRetraceable() {
        val error = IllegalStateException("PRIVATE")
        error.stackTrace = arrayOf(
            StackTraceElement("o84", "b", "PRIVATE", 42),
            StackTraceElement("v74", "a", "PRIVATE", 26),
        )
        val line = Entry(E.app_crash).apply { failure(error, stack = true) }.line(1, 0, 7, 42, 3)
        assertTrue(line.contains("o84.b:42"))
        assertTrue(line.contains("v74.a:26"))
        assertFalse(line.contains("PRIVATE"))
    }

    @Test fun clearRestoresTheProcessHeaderBeforeLaterEvents() {
        val mirror = mutableListOf<String>()
        EventWriter({ Journal(dir, counter) }, header, { mirror += it }).use { writer ->
            writer.offer("""{"seq":2}""")
            writer.clearLog()
            assertEquals(listOf(header), files().single().readLines())
            writer.offer("""{"seq":3}""")
        }
        assertEquals(listOf(header, """{"seq":3}"""), files().single().readLines())
        assertEquals(listOf(header, """{"seq":2}""", header, """{"seq":3}"""), mirror)
    }

    @Test fun unavailableStorageRetriesOnlyOnDemandAndRecoversWithOneHeader() {
        var time = 0L
        var attempts = 0
        val mirror = mutableListOf<String>()
        EventWriter({
            when (++attempts) {
                1 -> null
                2 -> throw java.io.IOException()
                else -> Journal(dir, counter)
            }
        }, header, { mirror += it }, nowMs = { time }).use { writer ->
            fun unavailable() {
                assertThrows(ExecutionException::class.java) { writer.submit { snapshot() } }
            }
            unavailable()
            time = 4999
            repeat(50) { writer.offer("""{"seq":2}""") }
            unavailable()
            assertEquals(1, attempts)
            time = 5000
            writer.offer("""{"seq":3}""")
            unavailable()
            time = 9999
            unavailable()
            assertEquals(2, attempts)
            assertFalse(dir.exists())
            time = 10000
            writer.offer("""{"seq":4}""")
            writer.crash("""{"seq":5}""")
            assertEquals(listOf(header, """{"seq":4}""", """{"seq":5}"""), files().single().readLines())
            assertEquals(files().single().readLines(), mirror)
            assertEquals(3, attempts)
        }
    }

    @Test fun networkChangesCompareOnlyRecordedFieldsPerNetworkUntilLoss() {
        val changes = NetworkChanges<Int>()
        val initial = NetworkFields(false, false, false, false, false)
        assertTrue(changes.changed(1, initial))
        assertTrue(changes.changed(2, initial))
        assertFalse(changes.changed(1, initial.copy()))
        for (next in listOf(
            initial.copy(wifi = true), initial.copy(cellular = true), initial.copy(ethernet = true),
            initial.copy(vpn = true), initial.copy(validated = true),
        )) {
            assertTrue(changes.changed(1, next))
            assertFalse(changes.changed(1, next.copy()))
            assertTrue(changes.changed(1, initial))
        }
        changes.lost(1)
        assertTrue(changes.changed(1, initial))
        assertFalse(changes.changed(2, initial))
    }

    @Test fun clockSampleIncludesPrecisionAndRoundTrip() {
        assertEquals(Sample(50, 25), sample(1025, 1100, 50, 1))
        assertEquals(Sample(50, 1024), sample(1025, 1100, 50, 1000))
    }
}
