package org.jarsi.arkphone.util

import org.jarsi.arkphone.data.model.Contact

/** Index all phone rows once per contact snapshot. Six digits is the shortest
 * suffix that can match different national and international forms in sameCaller. */
class SavedNumbers(contacts: List<Contact>) {
    private val bySuffix = contacts.asSequence()
        .flatMap { listOfNotNull(it.phoneNumber) + it.otherNumbers }
        .groupBy(::suffix)

    private fun suffix(value: String) = value.filter(Char::isDigit).takeLast(6)

    operator fun contains(number: String): Boolean =
        bySuffix[suffix(number)]?.any { sameCaller(number, it) } == true
}
