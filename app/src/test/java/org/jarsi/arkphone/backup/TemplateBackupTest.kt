package org.jarsi.arkphone.backup

import kotlinx.serialization.json.*
import org.jarsi.arkphone.data.MessageTemplate
import org.junit.Assert.*
import org.junit.Test

class TemplateBackupTest {
    private val codec = BackupCodec()
    private val snapshot = BackupSnapshot(50, "1.31",
        listOf(BackupPreference("announce_caller", BackupPreference.Type.BOOLEAN, true)),
        listOf(BackupArkLink("1", "+1", "ARK-AAAA-AAAA", "Friend", "pk", 1)),
        listOf(BackupWhatsAppCall("A", "123", "INCOMING", 3, 5, false, "com.whatsapp")),
        listOf(MessageTemplate("id", "Trip", "A\nB")))

    @Test fun oldReaderAcceptsANewFileAndKeepsEveryOldSection() {
        val newer = JsonObject(snapshot.toJson() + ("callLooks" to Json.parseToJsonElement(
            """[{"numbers":["+358401234567"],"color":"meri","changed":42}]"""
        )))
        val file = codec.encode(BackupSnapshot.fromJson(newer), null)
        val envelope = Json.parseToJsonElement(String(file, Charsets.UTF_8)).jsonObject
        assertEquals(newer["callLooks"], envelope.getValue("payload").jsonObject["callLooks"])
        assertTrue("messageTemplates" in envelope.getValue("payload").jsonObject)
        // v1.30 unencrypted envelope checks and its original payload decoder below.
        require(envelope.getValue("format").jsonPrimitive.content == "arkphone-backup")
        require(envelope.getValue("version").jsonPrimitive.int == 1)
        require(!envelope.getValue("encrypted").jsonPrimitive.boolean)
        assertEquals(snapshot.copy(messageTemplates = null), fromJson130(envelope.getValue("payload").jsonObject))
        assertEquals(newer, codec.decode(file, null).toJson())
    }

    @Test fun malformedRowsDoNotPoisonOtherRowsOrSettings() {
        val valid = (1..52).map { MessageTemplate("id$it", "🙂".repeat(40), "🙂".repeat(1000)) }
        val invalid = listOf(MessageTemplate("a", "", "  \n"), MessageTemplate("b", "🙂".repeat(41), "ok"),
            MessageTemplate("c", "", "🙂".repeat(1001)))
        val payload = snapshot.copy(messageTemplates = invalid + valid.take(1) + valid).toJson()
        val mixed = JsonArray(listOf(JsonNull, JsonPrimitive(false), buildJsonObject {
            put("id", "d"); put("text", 123)
        }) + payload.getValue("messageTemplates").jsonArray)
        val decoded = BackupSnapshot.fromJson(JsonObject(payload + ("messageTemplates" to mixed)))
        val clean = BackupSanitizer.sanitize(decoded)
        assertEquals(valid.take(50), clean.messageTemplates)
        assertEquals(snapshot.preferences, clean.preferences)
        assertNull(BackupSnapshot.fromJson(JsonObject(payload + ("messageTemplates" to JsonNull))).messageTemplates)
    }

    @Test fun exactEnvelopeBudgetSkipsLargeMiddleImageButIncludesNextInEitherFormat() {
        val pictures = listOf(ByteArray(135) { 1 }, ByteArray(500) { 2 }, ByteArray(46) { 3 })
        val looks = pictures.indices.map { BackupLook(listOf("040123456$it"), "meri", 10L - it) }
        val base = snapshot.copy(callLooks = looks)
        val expected = base.copy(callLooks = looks.mapIndexed { i, row ->
            if (i == 1) row else row.copy(picture = java.util.Base64.getEncoder().encodeToString(pictures[i]))
        })
        for (pw in listOf(null, "pass")) {
            val limit = codec.encode(expected, pw, 1000).size
            val visits = mutableListOf<Int>()
            val reverse = base.copy(callLooks = looks.reversed())
            codec.pack(reverse, pw, 1000, limit) { visits += it; pictures[2 - it] }
            assertEquals(listOf(2, 1, 0), visits)
            val packed = codec.pack(base, pw, 1000, limit) { pictures[it] }
            assertEquals(1, packed.omitted)
            assertEquals(expected, packed.snapshot)
            val bytes = codec.encode(packed.snapshot, pw, 1000)
            assertEquals(limit, bytes.size)
            assertEquals(expected, codec.decode(bytes, pw))
            assertEquals(2, codec.pack(base, pw, 1000, limit - 5) { pictures[it] }.omitted)
            try {
                codec.pack(base, pw, 1000, codec.encode(base, pw, 1000).size - 1) { fail(); null }
                fail()
            } catch (e: BackupException) { assertEquals(BackupError.TooLarge, e.error) }
        }
    }

    @Test fun unknownColourTooManyNumbersBadTypesAndPathsNeverBecomeLocalReferences() {
        val row = BackupLook(listOf("0401234567"), "meri", 1)
        val json = snapshot.copy(callLooks = listOf(row)).toJson()
        val good = json.getValue("callLooks").jsonArray.single().jsonObject
        val mixed = JsonArray(listOf(JsonNull,
            JsonObject(good + ("color" to JsonPrimitive("bad"))),
            JsonObject(good + ("numbers" to JsonArray(List(17) { JsonPrimitive("040123456$it") }))),
            JsonObject(good + ("numbers" to JsonArray(listOf(JsonPrimitive(123))))),
            JsonObject(good + ("path" to JsonPrimitive("../settings")))))
        val parsed = BackupSanitizer.sanitize(BackupSnapshot.fromJson(JsonObject(json + ("callLooks" to mixed))))
        assertEquals(listOf(row), parsed.callLooks)
        assertEquals(4, parsed.invalidLooks)
        assertFalse(parsed.toJson().toString().contains("../settings"))
        val huge = JsonArray(List(501) { good })
        val bounded = BackupSnapshot.fromJson(JsonObject(json + ("callLooks" to huge)))
        assertEquals(500, bounded.callLooks!!.size)
        assertEquals(1, bounded.invalidLooks)
    }

    @Test fun productionLimitIncludesActualEncodedEnvelopeAndSkipsOversizeReads() {
        val limit = org.jarsi.arkphone.ui.settings.BackupViewModel.MAX_FILE_BYTES
        assertEquals(16 * 1024 * 1024, limit)
        val full = ByteArray(512 * 1024) { 7 }
        val rows = (1..30).map { BackupLook(listOf("04012345$it"), "meri", it.toLong()) }
        for (pw in listOf(null, "pass")) {
            var reads = 0
            val packed = codec.pack(snapshot.copy(callLooks = rows), pw, 1000, limit,
                pictureSize = { full.size.toLong() }) { reads++; full }
            val kept = if (pw == null) 23 else 17
            assertEquals(kept, reads)
            assertEquals(rows.size - kept, packed.omitted)
            assertEquals(rows.takeLast(kept), packed.snapshot.callLooks!!.filter { it.picture != null }
                .map { it.copy(picture = null) })
            val bytes = codec.encode(packed.snapshot, pw, 1000)
            assertTrue(bytes.size <= limit)
            assertEquals(packed.snapshot, codec.decode(bytes, pw))
        }
    }
}

// Frozen from v1.30 BackupSnapshot.kt. Keep this independent of the current reader.
private fun fromJson130(json: JsonObject): BackupSnapshot = BackupSnapshot(
    createdAtMillis = json.required("createdAtMillis").jsonPrimitive.long,
    appVersion = json.required("appVersion").jsonPrimitive.content,
    preferences = json.required("preferences").jsonArray.map { preferenceFromJson(it.jsonObject) },
    arkLinks = json.required("arkLinks").jsonArray.map { arkLinkFromJson(it.jsonObject) },
    whatsAppCalls = json.required("whatsAppCalls").jsonArray.map { whatsAppCallFromJson(it.jsonObject) },
)

private fun JsonObject.required(key: String): JsonElement =
    this[key] ?: throw IllegalArgumentException("missing $key")

private fun JsonObject.nullableString(key: String): String? =
    this[key]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.content

private fun preferenceFromJson(json: JsonObject): BackupPreference {
    val key = json.required("key").jsonPrimitive.content
    val type = BackupPreference.Type.fromWire(json.required("type").jsonPrimitive.content)
        ?: throw IllegalArgumentException("unknown preference type")
    val raw = json.required("value")
    val value: Any = when (type) {
        BackupPreference.Type.STRING -> raw.jsonPrimitive.content
        BackupPreference.Type.INT -> raw.jsonPrimitive.int
        BackupPreference.Type.LONG -> raw.jsonPrimitive.long
        BackupPreference.Type.FLOAT -> raw.jsonPrimitive.float
        BackupPreference.Type.DOUBLE -> raw.jsonPrimitive.double
        BackupPreference.Type.BOOLEAN -> raw.jsonPrimitive.boolean
        BackupPreference.Type.STRING_SET -> raw.jsonArray.map { it.jsonPrimitive.content }.toSet()
    }
    return BackupPreference(key, type, value)
}

private fun arkLinkFromJson(json: JsonObject): BackupArkLink = BackupArkLink(
    numberKey = json.required("numberKey").jsonPrimitive.content,
    number = json.required("number").jsonPrimitive.content,
    code = json.required("code").jsonPrimitive.content,
    nickname = json.required("nickname").jsonPrimitive.content,
    publicKey = json.required("publicKey").jsonPrimitive.content,
    linkedAtMillis = json.required("linkedAtMillis").jsonPrimitive.long,
)

private fun whatsAppCallFromJson(json: JsonObject): BackupWhatsAppCall = BackupWhatsAppCall(
    callerName = json.nullableString("callerName"),
    callerNumber = json.nullableString("callerNumber"),
    type = json.required("type").jsonPrimitive.content,
    timestampMillis = json.required("timestampMillis").jsonPrimitive.long,
    durationSeconds = json.required("durationSeconds").jsonPrimitive.long,
    isVideo = json.required("isVideo").jsonPrimitive.boolean,
    sourcePackage = json.required("sourcePackage").jsonPrimitive.content,
)
