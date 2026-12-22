package org.jarsi.arkphone.messaging

import java.time.LocalDate

private val keyword = Regex(
    listOf(
        "tunnusluku|código|codigo|codice|PIN|OTP|2FA|MFA",
        // Finnish compound + case and possessive, Estonian compound + case.
        """[\p{L}\p{M}]*koodi(?:n|in|t|(?:a|ssa|sta|lla|lta|lle|na|ksi|tta)?(?:ni|si|mme|nne|nsa)?)""",
        """[\p{L}\p{M}]*kood(?:i(?:ga|le|lt|l|sse|s|st|ks|ni|na|ta|d)?|e)?""",
        // Swedish compounds and definite forms. Polish case endings on the standalone stem.
        """[\p{L}\p{M}]*kod(?:en|er|erna)?s?""",
        "kod(?:u|em|zie|y|ów|om|ami|ach)",
        """[а-яё]*код(?:а|у|ом|е|ы|ов|ам|ами|ах)?""",
        // German -ung or -ion + linking s (Bestätigungscode, Transaktionscode) and other common stems.
        // Unrestricted *code would also match postcode and barcode.
        """(?:[\p{L}\p{M}]+(?:ung|ion)s|pass|sicherheits|einmal|anmelde|zugangs|freigabe|freischalt|""" +
            """prüf|abhol|login|einlogg|entsperr|geräte)?codes?""",
    ).joinToString("|", prefix = """(?<![\p{L}\p{M}\p{N}_])(?:""", postfix = """)(?![\p{L}\p{M}\p{N}_])"""),
    RegexOption.IGNORE_CASE,
)
private val candidate = Regex(
    """(?<![\p{L}\p{M}\p{N}_])(?:G-)?([0-9]{3}[ -][0-9]{3}|[0-9]{4,8})(?![\p{L}\p{M}\p{N}_])""",
    RegexOption.IGNORE_CASE,
)
private const val currency = """(?:EUR|USD|GBP|SEK|NOK|PLN|RUB|CHF|BRL|CAD|AUD|kr|zł|руб|euros?|dollars?)"""
private val beforeAmount = Regex("""(?:\b$currency|\p{Sc})\s*$""", RegexOption.IGNORE_CASE)
private val afterAmount = Regex("""^\s*(?:$currency\b|\p{Sc})""", RegexOption.IGNORE_CASE)
private const val numberGap = """[\s().,/:–-]*"""
private val numericSeparator = Regex(numberGap)
private val repeatSeparator = Regex("""[.,]?\s+""")
private val beforeNumber = Regex("""(?:[+\p{N}]$numberGap|\b(?:tel|phone|mobile|puh)\.?\s*:?\s*)$""",
    RegexOption.IGNORE_CASE)
private val afterNumber = Regex("""^$numberGap\p{N}""")

// Reject plausible compact calendar dates without rejecting arbitrary eight-digit codes.
private fun compactDate(value: String): Boolean {
    if (value.length != 8) return false
    fun date(year: Int, month: Int, day: Int) = year in 1900..2099 &&
        runCatching { LocalDate.of(year, month, day) }.isSuccess
    val first = value.take(2).toInt()
    val second = value.substring(2, 4).toInt()
    val year = value.takeLast(4).toInt()
    return date(year, second, first) || date(year, first, second) ||
        date(value.take(4).toInt(), value.substring(4, 6).toInt(), value.takeLast(2).toInt())
}

private fun MatchResult.digits() = groupValues[1].filter { it in '0'..'9' }

private fun isNear(body: String, word: MatchResult, hit: MatchResult): Boolean {
    val start = minOf(word.range.last, hit.range.last) + 1
    val end = maxOf(word.range.first, hit.range.first)
    // "Pin" is also an ordinary noun or verb. Accept it only as a direct label.
    return end - start in 0..40 && (!word.value.equals("pin", ignoreCase = true) ||
        body.substring(start, end).all { it.isWhitespace() || it in ":-=" })
}

/** SMS only. An origin footer may repeat the code. A distinct candidate anywhere still vetoes it. */
internal fun verificationCode(body: String): String? {
    val hits = candidate.findAll(body).toList()
    val digits = hits.firstOrNull()?.digits() ?: return null
    if (compactDate(digits) || hits.any { it.digits() != digits }) return null

    var previousEnd = 0
    for ((index, hit) in hits.withIndex()) {
        val gap = body.substring(previousEnd, hit.range.first)
        // Allow a separate repetition, but keep rejecting numbers joined like 1234-1234.
        if (index > 0 && numericSeparator.matches(gap) && !repeatSeparator.matches(gap)) return null
        previousEnd = hit.range.last + 1
        val left = gap.trimEnd()
        val right = body.substring(previousEnd, hits.getOrNull(index + 1)?.range?.first ?: body.length).trimStart()
        if (beforeAmount.containsMatchIn(left) || afterAmount.containsMatchIn(right) ||
            beforeNumber.containsMatchIn(left) || afterNumber.containsMatchIn(right)) return null
    }
    val nearby = keyword.findAll(body).any { word -> hits.any { isNear(body, word, it) } }
    return if (nearby) digits else null
}
