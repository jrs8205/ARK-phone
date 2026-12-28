package org.jarsi.arkphone.looks

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jarsi.arkphone.backup.BackupCodec
import org.jarsi.arkphone.backup.BackupLook
import org.jarsi.arkphone.backup.BackupSnapshot
import org.jarsi.arkphone.backup.PackedBackup
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.util.DialingRegion
import org.jarsi.arkphone.util.PermissionChecker

data class CallLook(val id: String, val color: String?, val picture: LookPicture?)
data class LoadedLook(val color: String?, val bitmap: android.graphics.Bitmap?)
class CallerMatch(val contact: LookContact, val loadLook: suspend () -> LoadedLook?)
data class LookCounts(val matched: Int, val leftOut: Int)

@Serializable
private data class Entry(
    val id: String,
    val who: LookIdentity,
    val changed: Long,
    val color: String?,
    val picture: String?,
)

private fun token() = UUID.randomUUID().toString()
private val safeToken = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** Files are immutable. Only the preferences pointer publishes a generation.
 * All writers (including restore and orphan collection) use the same mutex. */
@Singleton
class CallLookRepository internal constructor(
    private val dir: File,
    private val data: DataStore<Preferences>,
    private val clock: Clock,
    private val io: CoroutineDispatcher,
    private val contacts: (String?) -> LookBook?,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        data: DataStore<Preferences>,
        clock: Clock,
        @IoDispatcher io: CoroutineDispatcher,
        permission: PermissionChecker,
        region: DialingRegion,
    ) : this(File(context.noBackupFilesDir, "call-looks"), data, clock, io,
        AndroidLookContacts(context.contentResolver, permission, region)::read)

    companion object {
        internal val indexKey = stringPreferencesKey("call_looks_index")
    }

    private val mutex = Mutex()

    /** Fail closed on a denied permission, null cursor, unreadable file or provider exception. */
    private inline fun <T> optional(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend inline fun read(onDamaged: (IOException) -> List<Entry> = { throw it }): List<Entry> {
        val key = data.data.first()[indexKey] ?: return emptyList()
        if (!safeToken.matches(key)) return emptyList()
        val file = File(dir, "$key.json")
        if (!file.exists()) return emptyList()
        return try {
            readIndex(file)
        } catch (e: IOException) {
            // Never mask a DataStore failure or let cleanup collect a damaged generation.
            onDamaged(e)
        }
    }

    private fun readIndex(file: File): List<Entry> {
        val entries = try {
            Json.decodeFromString<List<Entry>>(file.readText())
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid call look index", e)
        }
        if (entries.size > MAX_LOOKS || entries.any {
                !safeToken.matches(it.id) || it.picture?.let { name -> !safeToken.matches(name) } == true ||
                    it.who.numbers.size > MAX_NUMBERS || (it.color != null && it.color !in lookColors)
            }) throw IOException("Invalid call look entry")
        return entries
    }

    private fun write(extension: String, bytes: ByteArray): String {
        dir.mkdirs()
        val key = token()
        FileOutputStream(File(dir, "$key.$extension")).use {
            it.write(bytes)
            it.fd.sync()
        }
        return key
    }

    private suspend fun publish(entries: List<Entry>, commit: suspend (String) -> Unit) {
        require(entries.size <= MAX_LOOKS)
        val key = write("json", Json.encodeToString(entries).toByteArray())
        commit(key)
        collect(key, entries)
    }

    private fun collect(index: String?, entries: List<Entry>) {
        val keep = entries.mapNotNull { it.picture?.let { id -> "$id.jpg" } }.toSet()
        dir.listFiles()?.forEach { file ->
            if (file.name != "$index.json" && file.name !in keep && file.isFile) file.delete()
        }
    }

    private suspend fun publish(entries: List<Entry>) =
        publish(entries) { key -> data.edit { it[indexKey] = key } }

    /** Read the picker once, without trusting a provider to return identical data on repeated opens. */
    suspend fun draft(resolver: ContentResolver, uri: Uri): LookPicture? = withContext(io) {
        mutex.withLock {
            optional {
                dir.mkdirs()
                val scratch = File(dir, token() + ".tmp")
                try {
                    resolver.openInputStream(uri)?.use { input ->
                        scratch.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > 64L * 1024 * 1024) return@optional null
                                out.write(buf, 0, n)
                            }
                        }
                    } ?: return@optional null
                    LookPicture.fromFile(scratch)
                } finally {
                    scratch.delete()
                }
            }
        }
    }

    /** The screen can publish the contact before reading any files. Reuse this
     * snapshot for the look so no second lookup can pick a different person. */
    suspend fun identify(numbers: List<String>): CallerMatch? = withContext(io) {
        if (numbers.isEmpty() || !numbers.all(::usableNumber)) return@withContext null
        optional {
            val book = contacts(numbers.first()) ?: return@optional null
            val who = book.byNumbers(numbers) ?: return@optional null
            CallerMatch(who) {
                withContext(io) {
                    optional {
                        find(read(), book, who.id)?.let { LoadedLook(it.color, it.picture?.bitmap()) }
                    }
                }
            }
        }
    }

    suspend fun identify(number: String): CallerMatch? = identify(listOf(number))

    suspend fun contactForNumber(number: String?): LookContact? = number?.let { identify(it)?.contact }

    suspend fun forNumber(number: String?): CallLook? = withContext(io) {
        if (!usableNumber(number)) return@withContext null
        optional {
            val entries = read()
            if (entries.isEmpty()) return@optional null
            val book = contacts(number) ?: return@optional null
            val contact = book.byNumber(number!!) ?: return@optional null
            find(entries, book, contact.id)
        }
    }

    suspend fun forContact(id: Long): CallLook? = withContext(io) {
        optional { find(read(), contacts(null) ?: return@optional null, id) }
    }

    private fun find(entries: List<Entry>, book: LookBook, id: Long): CallLook? {
        val row = entries.filter { book.resolve(it.who).contact?.id == id }.maxByOrNull { it.changed } ?: return null
        val picture = row.picture?.let { LookPicture.local(File(dir, "$it.jpg")) }
        if (row.color == null && picture == null) return null
        return CallLook(row.id, row.color, picture)
    }

    /** Keep unresolved identities on a provider failure or a split. Newer wins on a merge. */
    private fun refresh(entries: List<Entry>, book: LookBook): List<Entry> {
        val seen = mutableSetOf<Long>()
        return entries.sortedByDescending { it.changed }.mapNotNull { row ->
            val resolution = book.resolve(row.who)
            val who = resolution.contact ?: return@mapNotNull row.takeUnless { resolution.confirmed }
            if (!seen.add(who.id)) return@mapNotNull null
            row.copy(who = who.identity())
        }
    }

    suspend fun save(id: Long, color: String?, picture: LookPicture?): Boolean =
        change(id, color, picture, keepColor = false)

    suspend fun removePicture(id: Long): Boolean = change(id, null, null, keepColor = true)

    suspend fun reset(id: Long): Boolean = change(id, null, null, keepColor = false)

    private suspend fun change(id: Long, color: String?, picture: LookPicture?, keepColor: Boolean) =
        withContext(io) {
            mutex.withLock {
                if (color != null && color !in lookColors) return@withLock false
                val book = optional { contacts(null) } ?: return@withLock false
                val who = book.contacts[id] ?: return@withLock false
                val entries = refresh(read { emptyList() }, book)
                // A previously merged contact can split while retaining the same numeric id.
                val identity = who.identity()
                val old = entries.firstOrNull { it.who == identity }
                val next = entries.filterNot { it == old }.toMutableList()
                val chosen = if (keepColor) old?.color else color
                if (chosen != null || picture != null) {
                    if (who.numbers.isEmpty() || next.size >= MAX_LOOKS) return@withLock false
                    val image = picture?.let { write("jpg", it.jpeg) }
                    next.add(0, Entry(old?.id ?: token(), identity, clock.nowMillis(), chosen, image))
                }
                publish(next)
                true
            }
        }

    /** Independent of the ARK admission hold and the table write lock. */
    suspend fun cleanUp() = withContext(io) {
        mutex.withLock {
            val current = read()
            val updated = if (current.isEmpty()) current else optional {
                contacts(null)?.let { refresh(current, it) }
            } ?: current
            if (current != updated) publish(updated) else collect(data.data.first()[indexKey], current)
        }
    }

    private suspend fun forExport(): List<Entry>? {
        val current = read { return null }
        if (current.isEmpty()) return current
        return optional { contacts(null)?.let { refresh(current, it) } } ?: current
    }

    private fun Entry.portable() = BackupLook(who.numbers, color, changed)

    internal suspend fun exportRows() = withContext(io) {
        mutex.withLock { forExport().orEmpty().map { it.portable() } }
    }

    internal suspend fun pack(snapshot: BackupSnapshot, codec: BackupCodec, password: String?,
                              iterations: Int, limit: Int): PackedBackup = withContext(io) {
        mutex.withLock {
            val rows = forExport()
                ?: return@withLock codec.pack(snapshot.copy(callLooks = null), password, iterations, limit) { null }
            val pictures = rows.map { row -> row.picture?.let { File(dir, "$it.jpg") } }
            codec.pack(snapshot.copy(callLooks = rows.map { it.portable() }), password, iterations, limit,
                pictureSize = { pictures[it]?.length() }) { i ->
                pictures[i]?.let { LookPicture.local(it)?.jpeg ?: byteArrayOf() }
            }
        }
    }

    private data class Plan(val rows: List<Entry>, val counts: LookCounts)

    /** Match against this phone only. Re-evaluate on apply, since contacts or permission can change. */
    private suspend fun plan(batch: List<BackupLook>, stage: Boolean): Plan {
        val total = batch.size
        val book = optional { contacts(null) } ?: return Plan(emptyList(), LookCounts(0, total))
        val current = read { emptyList() }
        val retained = optional { refresh(current, book) } ?: return Plan(emptyList(), LookCounts(0, total))
        val next = retained.associateBy { it.id }.toMutableMap()
        val existing = retained.associateBy { it.who }
        val installed = mutableSetOf<Long>()
        for (row in batch.take(MAX_LOOKS).mapNotNull(BackupLook::checked).sortedByDescending { it.changed }) {
            val who = book.match(row.numbers) ?: continue
            val identity = who.identity()
            val old = existing[identity]
            if (who.id in installed || (old == null && next.size >= MAX_LOOKS)) continue
            val picture = row.picture?.let { LookPicture.restore(it) }
            if (row.color == null && picture == null) continue
            installed.add(who.id)
            val image = if (stage && picture != null) write("jpg", picture.jpeg) else null
            val id = old?.id ?: token()
            next[id] = Entry(id, identity, row.changed, row.color, image)
        }
        return Plan(next.values.toList(), LookCounts(installed.size, total - installed.size))
    }

    internal suspend fun preview(batch: List<BackupLook>) = withContext(io) {
        mutex.withLock { plan(batch, false).counts }
    }

    internal suspend fun withRestore(batch: List<BackupLook>?, commit: suspend (String?) -> Unit) = withContext(io) {
        mutex.withLock {
            val plan = batch?.takeIf { it.isNotEmpty() }?.let { plan(it, true) }
            if (plan == null || plan.counts.matched == 0) commit(null)
            else publish(plan.rows, commit)
        }
    }
}
