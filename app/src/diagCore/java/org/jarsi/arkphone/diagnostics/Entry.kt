package org.jarsi.arkphone.diagnostics

import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class Sample(val offsetMs: Long, val uncertaintyMs: Long)

internal fun sample(sentWall: Long, server: Long, rtt: Long, precision: Long): Sample =
    Sample(server - sentWall - rtt / 2, (rtt + 1) / 2 + precision - 1)

/** Values supplied by an account, peer, notification, exception or transport are untrusted. */
internal class Entry(private val kind: E) : Fields {
    private val values = linkedMapOf<String, JsonPrimitive>()

    override fun num(key: K, value: Number?) {
        if (value != null) values[key.name] = JsonPrimitive(value.toLong())
    }

    override fun flag(key: K, value: Boolean?) {
        if (value != null) values[key.name] = JsonPrimitive(value)
    }

    override fun choice(key: K, value: Enum<*>?) = text(key.name, value?.name)

    private fun text(key: String, value: String?) {
        if (value != null) values[key] = JsonPrimitive(value)
    }

    override fun phone(value: String?) {
        val digits = value?.filter { it in '0'..'9' }.orEmpty()
        if (digits.length > 3) text("lastDigits", digits.takeLast(3))
    }

    override fun peer(value: String?) = text("peer", value?.takeIf(code::matches))
    override fun localId(value: String?) = text("localId", value?.takeIf(uuid::matches))
    override fun deliveryId(value: String?) = text("deliveryId", value?.takeIf(uuid::matches))
    override fun callId(value: String?) = text("callId", value?.takeIf(uuid::matches))
    override fun reason(value: String?) = text("reason", value?.let { if (it in reasons) it else "other" })
    override fun channel(value: String?) = text("channel", value?.takeIf(channels::contains))
    override fun frameType(value: String?) = text("type", value?.let { if (it in types) it else "unknown" })

    override fun failure(error: Throwable, stack: Boolean) {
        text("exception", error.javaClass.name.take(160))
        if (stack) {
            // No Throwable.toString(), messages, source file strings or arbitrary nested metadata.
            val frames = mutableListOf<String>()
            var cause: Throwable? = error
            repeat(6) {
                val current = cause ?: return@repeat
                frames.add(current.javaClass.name.take(160))
                for (frame in current.stackTrace.take(160)) {
                    val owner = frame.className
                    if (!owner.matches(className) || !frame.methodName.matches(methodName)) continue
                    if (owner.startsWith("org.jarsi.arkphone.") || owner.startsWith("java.") ||
                        owner.startsWith("android.") || owner.startsWith("kotlin.") ||
                        owner.startsWith("kotlinx.") || owner.startsWith("okhttp3.") ||
                        owner.matches(obfuscated)
                    ) {
                        frames.add((owner + "." + frame.methodName).take(180) + ":" + frame.lineNumber)
                    }
                }
                cause = current.cause
            }
            text("stack", frames.joinToString(" | ").take(12000))
        }
    }

    fun metadata(model: String, release: String, build: String) {
        text("model", model.take(80))
        text("android", release.take(24))
        text("build", build.take(64))
    }

    fun component(type: Class<*>) = text("component", type.simpleName.take(100))

    fun connection(value: String?) = text("connectionId", value?.takeIf(uuid::matches))

    fun line(seq: Long, wall: Long, elapsed: Long, pid: Int, thread: Long): String {
        val row = linkedMapOf(
            "schema" to JsonPrimitive("ark-events-v1"),
            "utc" to JsonPrimitive(format.format(Instant.ofEpochMilli(wall))),
            "elapsedMs" to JsonPrimitive(elapsed),
            "pid" to JsonPrimitive(pid),
            "thread" to JsonPrimitive(thread),
            "seq" to JsonPrimitive(seq),
            "area" to JsonPrimitive(kind.name.substringBefore('_')),
            "event" to JsonPrimitive(kind.name),
        )
        row.putAll(values)
        return JsonObject(row).toString()
    }

    private companion object {
        val format = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
        val uuid = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        val code = Regex("ARK-[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{4}-[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{4}")
        val className = Regex("[A-Za-z0-9_$.]{1,160}")
        val methodName = Regex("[A-Za-z0-9_$-]{1,160}|<init>|<clinit>")
        val obfuscated = Regex("[a-zA-Z][a-zA-Z0-9]{0,4}(?:[.][a-zA-Z0-9$]{1,8}){0,3}")
        val types = setOf("call-offer", "call-answer", "call-end", "ice-candidate", "call-reject",
            "delivery-ready", "delivery-accepted", "delivery-ack",
            "call-ringing", "reach-query", "reach-reply", "ping", "pong", "error", "incoming-call")
        val reasons = setOf("superseded", "microphone-failed", "peer-hangup", "local-hangup", "rejected",
            "local-reject", "media-error", "connection-failed", "no-turn", "error", "unknown-type",
            "invalid-peer", "unknown-peer", "bad-json", "too-large", "technical-failure", "")
        val channels = setOf("incoming_calls_v2", "incoming_calls_ark_v2", "incoming_calls_ark_silent_v2",
            "incoming_calls_silent_v2", "incoming_calls_silenced", "incoming_calls_display",
            "incoming_calls_carrier_display", "incoming_calls_ark_display", "ongoing_calls_v2",
            "missed_calls", "blocked_calls", "messages", "scheduled_sms", "scheduled_messages")
    }
}
