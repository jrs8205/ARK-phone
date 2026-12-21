package org.jarsi.arkphone.util

import org.jarsi.arkphone.data.model.Contact

/** Parse once for a list. A lone zero must never match an empty suffix. */
internal class PhoneSearch(query: String) {
    private val query = query.trim()
    private val digits = query.filter(Char::isDigit)
    private val withoutTrunk = digits.takeIf { it.length > 1 && it.startsWith('0') }?.drop(1)

    fun matches(name: String?, number: String?): Boolean =
        query.isBlank() || name?.contains(query, ignoreCase = true) == true || matchesNumber(number)

    private fun matchesNumber(number: String?): Boolean {
        if (digits.isEmpty() || number == null) return false
        val candidate = number.filter(Char::isDigit)
        return candidate.contains(digits) || (withoutTrunk != null && candidate.contains(withoutTrunk))
    }

    /** The row, clipboard and call action must all use the same number. */
    fun match(contact: Contact): Contact? {
        if (matches(contact.displayName, contact.phoneNumber)) return contact
        val number = contact.otherNumbers.firstOrNull(::matchesNumber) ?: return null
        return contact.copy(phoneNumber = number)
    }
}
