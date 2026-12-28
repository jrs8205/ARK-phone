package org.jarsi.arkphone.looks

import android.Manifest
import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.PhoneLookup
import android.provider.ContactsContract.RawContacts
import java.io.IOException
import kotlinx.serialization.Serializable
import org.jarsi.arkphone.data.dialNumberKey
import org.jarsi.arkphone.util.DialingRegion
import org.jarsi.arkphone.util.PermissionChecker
import org.jarsi.arkphone.util.isContactNumber

data class LookContact(
    val id: Long,
    val key: String,
    val rawIds: List<Long>,
    val numbers: List<String>,
    val name: String,
    val photoUri: String? = null,
)

@Serializable
internal data class LookIdentity(
    val contactId: Long,
    val key: String,
    val rawIds: List<Long>,
    val numbers: List<String>,
)

internal fun LookContact.identity() = LookIdentity(id, key, rawIds, numbers.take(MAX_NUMBERS))

internal const val MAX_LOOKS = 500
internal const val MAX_NUMBERS = 16
internal val lookColors = setOf("meri", "metsa", "liuske", "luumu", "taivas", "minttu", "hiekka", "laventeli")

internal fun usableNumber(raw: String?): Boolean = raw != null && raw.length <= 128 && isContactNumber(raw)

private fun number(raw: String, region: String): String? =
    raw.takeIf(::usableNumber)?.let { dialNumberKey(it, region) }
        ?.takeIf { it.length <= 32 && it.any(Char::isDigit) }

/** A single read of the phone book per operation, including batch restore.
 * Keep every number for ambiguity checks, even those past the portable limit. */
internal class LookBook(
    rows: List<LookContact>,
    private val region: String,
    private val lookup: (String) -> Set<Long> = { emptySet() },
    private val resolveKey: (LookIdentity) -> Long? = { null },
) {
    val contacts = rows.associate { row ->
        row.id to row.copy(numbers = row.numbers.mapNotNull { number(it, region) }.distinct())
    }
    private val byRaw = contacts.values.flatMap { c -> c.rawIds.map { it to c.id } }.toMap()
    private val byKey = contacts.values.associateBy { it.key }
    private val owners = contacts.values.flatMap { c -> c.numbers.map { it to c.id } }
        .groupBy({ it.first }, { it.second })

    fun byNumber(raw: String): LookContact? {
        val key = number(raw, region) ?: return null
        val only = owners[key]?.singleOrNull() ?: return null
        return contacts[only]?.takeIf { lookup(raw).all { it == only } }
    }

    /** Unlike a portable backup match, every linked number must be accounted for. */
    fun byNumbers(numbers: Collection<String>): LookContact? {
        var owner: LookContact? = null
        for (number in numbers) {
            val who = byNumber(number) ?: return null
            if (owner != null && owner.id != who.id) return null
            owner = who
        }
        return owner
    }

    fun match(numbers: List<String>): LookContact? {
        val ids = numbers.flatMap { owners[number(it, region)].orEmpty() }.distinct()
        return ids.singleOrNull()?.let(contacts::get)
    }

    /** Null with confirmed=true means deleted. A split or inconsistent query is inconclusive. */
    fun resolve(old: LookIdentity): Resolution {
        val ids = old.rawIds.mapNotNull(byRaw::get).distinct()
        if (ids.size > 1) return Resolution(null, false)
        val current = ids.singleOrNull()?.let(contacts::get) ?: byKey[old.key]
        if (current != null) return Resolution(current, true)
        val resolved = resolveKey(old)
        if (resolved != null) {
            // An old lookup URI can resolve by display name alone after deletion.
            val candidate = contacts[resolved] ?: return Resolution(null, false)
            if (old.numbers.any { it in candidate.numbers }) return Resolution(candidate, true)
        }
        return Resolution(null, old.contactId !in contacts)
    }

    data class Resolution(val contact: LookContact?, val confirmed: Boolean)
}

/** A null cursor is a failed read, never evidence of deletion. */
internal class AndroidLookContacts(
    private val resolver: ContentResolver,
    private val permission: PermissionChecker,
    private val region: DialingRegion,
) {
    private fun query(uri: Uri, vararg columns: String, each: (Cursor) -> Unit) {
        val cursor = resolver.query(uri, arrayOf(*columns), null, null, null)
            ?: throw IOException("Contacts unavailable")
        cursor.use { while (it.moveToNext()) each(it) }
    }

    private fun lookup(caller: String) = buildSet {
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(caller))
        query(uri, PhoneLookup.CONTACT_ID) { add(it.getLong(0)) }
    }

    /** One book for all linked numbers, with the same provider veto as a live call. */
    fun names(groups: Collection<Set<String>>): Map<Set<String>, String> {
        val book = read(null) ?: return emptyMap()
        return buildMap {
            for (numbers in groups) {
                val who = book.byNumbers(numbers) ?: continue
                if (who.name.isNotBlank()) put(numbers, who.name)
            }
        }
    }

    fun read(caller: String?): LookBook? {
        if (!permission.has(Manifest.permission.READ_CONTACTS)) return null
        val callerRows = caller?.let(::lookup).orEmpty()
        // PhoneLookup can omit national spellings when its region differs from the SIM.
        val phones = mutableMapOf<Long, MutableList<String>>()
        query(Phone.CONTENT_URI, Phone.CONTACT_ID, Phone.NUMBER) {
            if (!it.isNull(1)) phones.getOrPut(it.getLong(0)) { mutableListOf() }.add(it.getString(1))
        }
        val raws = mutableMapOf<Long, MutableList<Long>>()
        query(RawContacts.CONTENT_URI, RawContacts.CONTACT_ID, RawContacts._ID, RawContacts.DELETED) {
            if (it.getInt(2) == 0) raws.getOrPut(it.getLong(0)) { mutableListOf() }.add(it.getLong(1))
        }
        val contacts = mutableListOf<LookContact>()
        query(Contacts.CONTENT_URI, Contacts._ID, Contacts.LOOKUP_KEY, Contacts.DISPLAY_NAME_PRIMARY, Contacts.PHOTO_URI) {
            val id = it.getLong(0)
            val key = it.getString(1)
            if (key.isNullOrBlank()) throw IOException("Missing lookup key")
            contacts += LookContact(id, key, raws[id].orEmpty().sorted(),
                phones[id].orEmpty(), it.getString(2).orEmpty(), it.getString(3))
        }
        val present = contacts.map { it.id }.toSet()
        if (!present.containsAll(phones.keys) || !present.containsAll(raws.keys)) {
            throw IOException("Contacts changed during lookup")
        }
        if (!permission.has(Manifest.permission.READ_CONTACTS)) return null
        return LookBook(contacts, region.countryIso(), { if (it == caller) callerRows else lookup(it) }) { old ->
            val uri = Contacts.getLookupUri(old.contactId, old.key) ?: throw IOException("Invalid lookup")
            var resolved: Long? = null
            query(uri, Contacts._ID) { resolved = it.getLong(0) }
            resolved
        }
    }
}
