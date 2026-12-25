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
        val file = codec.encode(snapshot, null)
        val envelope = Json.parseToJsonElement(String(file, Charsets.UTF_8)).jsonObject
        assertTrue("messageTemplates" in envelope.getValue("payload").jsonObject)
        // v1.30 unencrypted envelope checks and its original payload decoder below.
        require(envelope.getValue("format").jsonPrimitive.content == "arkphone-backup")
        require(envelope.getValue("version").jsonPrimitive.int == 1)
        require(!envelope.getValue("encrypted").jsonPrimitive.boolean)
        assertEquals(snapshot.copy(messageTemplates = null), fromJson130(envelope.getValue("payload").jsonObject))
        assertEquals(snapshot, codec.decode(file, null))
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
