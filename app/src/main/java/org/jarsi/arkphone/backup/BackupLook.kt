package org.jarsi.arkphone.backup

import kotlinx.serialization.json.*
import org.jarsi.arkphone.looks.*

/** Only portable matching data. Contact keys, raw ids and filenames never cross devices. */
data class BackupLook(
    val numbers: List<String>,
    val color: String?,
    val changed: Long,
    val picture: String? = null,
) {
    internal fun toJson() = buildJsonObject {
        put("numbers", JsonArray(numbers.map(::JsonPrimitive)))
        color?.let { put("color", it) }
        put("changed", changed)
        picture?.let { put("picture", it) }
    }

    internal fun checked(): BackupLook? {
        if (changed < 0 || numbers.size !in 1..MAX_NUMBERS ||
            numbers.any { !usableNumber(it) || it.length > 32 }) return null
        val knownColor = color?.takeIf { it in lookColors }
        val boundedPicture = picture?.takeIf { it.length <= LookPicture.MAX_BASE64 }
        // A picture-only look may have been exported without its JPEG for lack of space.
        if (color != null && knownColor == null && boundedPicture == null) return null
        return copy(color = knownColor, picture = boundedPicture)
    }

    companion object {
        internal fun decode(element: JsonElement): BackupLook? {
            val obj = element as? JsonObject ?: return null
            fun text(item: JsonElement?) = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
            val numbers = obj["numbers"] as? JsonArray ?: return null
            if (numbers.size !in 1..MAX_NUMBERS) return null
            val color = if ("color" in obj) text(obj["color"]) ?: return null else null
            val changed = (obj["changed"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return null
            return BackupLook(numbers.map { text(it) ?: return null }, color, changed, text(obj["picture"])).checked()
        }
    }
}
