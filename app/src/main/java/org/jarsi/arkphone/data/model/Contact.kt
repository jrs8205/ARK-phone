package org.jarsi.arkphone.data.model

data class Contact(
    val id: Long,
    val displayName: String,
    val phoneNumber: String?,
    val photoUri: String?,
    val starred: Boolean,
    /** Other saved numbers, in provider order. The first remains the default. */
    val otherNumbers: List<String> = emptyList(),
)

/** Result of resolving a phone number against the device contacts. */
data class ContactMatch(
    val displayName: String?,
    val photoUri: String?,
    val contactId: Long? = null,
    val starred: Boolean = false,
    val lookupKey: String? = null,
)
