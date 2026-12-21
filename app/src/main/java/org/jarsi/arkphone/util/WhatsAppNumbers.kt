package org.jarsi.arkphone.util

private val PHONE_NUMBER = Regex("""\+?\d[\d\s()\-]{5,}\d""")

/** Strip wrappers only. A real name can contain meaningful joiners. */
internal fun String.trimWhatsAppMarks(): String = trim {
    it.isWhitespace() || it == '\u061c' || it in '\u200b'..'\u200f' ||
        it in '\u202a'..'\u202e' || it == '\u2060' || it in '\u2066'..'\u2069' || it == '\ufeff'
}

private fun String.hasEnoughDigits() = count(Char::isDigit) >= 7

/** Shared by notification parsing and older log rows. Separators don't count as digits. */
internal fun whatsAppNumberFromName(name: String?): String? =
    name?.trimWhatsAppMarks()?.takeIf { PHONE_NUMBER.matches(it) && it.hasEnoughDigits() }

/** Only the free-text fallback may extract part of a line. */
internal fun findWhatsAppNumber(text: String): String? =
    PHONE_NUMBER.find(text)?.value?.takeIf { it.hasEnoughDigits() }
