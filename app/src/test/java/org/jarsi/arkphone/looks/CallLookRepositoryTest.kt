package org.jarsi.arkphone.looks

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.datastore.preferences.core.edit
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.backup.BackupLook
import org.jarsi.arkphone.testing.InMemoryPreferencesDataStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CallLookRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val data = InMemoryPreferencesDataStore()
    private var now = 0L
    private val first = LookContact(1, "first", listOf(11), listOf("0401000002"), "A")
    private val other = LookContact(2, "other", listOf(22), listOf("0401000003"), "B")
    private var rows = listOf(first, other)
    private var lookup = emptySet<Long>()
    private var denied = false
    private var failed = false
    private val root get() = File(tmp.root, "call-looks")
    private fun open(resolveKey: (LookIdentity) -> Long? = { null }) =
        CallLookRepository(root, data, { ++now }, Dispatchers.IO) {
            if (failed) throw IOException()
            if (denied) null else LookBook(rows, "FI", { lookup }, resolveKey)
        }
    private fun files(ext: String) = root.listFiles().orEmpty().filter { it.extension == ext }

    @Test fun allLinkedNumbersMustResolveToTheSameOwnerForTheNameAndPicture() = runTest {
        val repo = open()
        val numbers = listOf("+358401000002", "0401000003")
        rows = listOf(first.copy(numbers = first.numbers + other.numbers))
        assertTrue(repo.save(1, "meri", draft()))
        val match = repo.identify(numbers)!!
        assertEquals(first.id, match.contact.id)
        assertNotNull(match.loadLook()!!.bitmap)
        rows = listOf(first, other.copy(name = first.name))
        assertNull(repo.identify(numbers))
        rows = listOf(first)
        assertNull(repo.identify(numbers))
        rows = listOf(first.copy(numbers = numbers), other)
        assertNull(repo.identify(numbers))
        denied = true
        assertNull(repo.identify(numbers))
    }

    @Test fun onePhoneBookReadForNameAndLookEvenWithTenThousandNumbers() = runTest {
        rows = (1..10_000).map { n ->
            LookContact(n.toLong(), "k$n", listOf(n.toLong()), listOf("040" + n.toString().padStart(7, '0')), "N$n")
        }
        var reads = 0
        val repo = CallLookRepository(root, data, { ++now }, Dispatchers.IO) {
            reads++
            LookBook(rows, "FI")
        }
        assertTrue(repo.save(9999, "meri", draft()))
        val start = System.nanoTime()
        val match = repo.identify("+358400009999")!!
        val found = System.nanoTime()
        assertEquals("N9999", match.contact.name)
        assertNotNull(match.loadLook()!!.bitmap)
        val end = System.nanoTime()
        println("10k FI host ns: contact=${found - start} look=${end - found}")
        assertEquals(2, reads)
        files("jpg").single().delete()
        assertEquals(LoadedLook("meri", null), match.loadLook())
        rows = rows + first.copy(id = 10001, numbers = listOf("0400009999"))
        assertNull(repo.identify("+358400009999"))
    }

    @Test fun regionAmbiguityHiddenAndReassignedNumbers() = runTest {
        val repo = open()
        assertTrue(repo.save(1, "meri", null))
        assertEquals("meri", open().forNumber("+358401000002")?.color)
        assertEquals("meri", repo.forNumber("00358401000002")?.color)
        for (n in listOf(null, "", "-1", "unknown", "#31#0401000002", "+46401000002")) {
            assertNull(repo.forNumber(n))
        }
        assertNull(LookBook(rows, "SE").byNumber("+358401000002"))
        lookup = setOf(1, 2)
        assertNull(repo.forNumber("0401000002"))
        lookup = emptySet()
        rows = listOf(first, other.copy(numbers = listOf("+358401000002")))
        assertNull(repo.forNumber("0401000002"))
        rows = listOf(other.copy(numbers = first.numbers))
        assertNull(repo.forNumber("0401000002"))
    }

    @Test fun renameNumberChangeAndMergeKeepNewestIdentityEvenWhenTheOlderIdSurvives() = runTest {
        val repo = open()
        repo.save(1, "meri", draft())
        val id = repo.forContact(1)!!.id
        rows = listOf(first.copy(key = "renamed", numbers = listOf("0401000004")), other)
        assertNull(repo.forNumber("0401000002"))
        assertEquals(id, repo.forNumber("0401000004")!!.id)
        repo.save(2, "luumu", null)
        val newer = repo.forContact(2)!!.id
        rows = listOf(first.copy(key = "renamed.other", rawIds = listOf(11, 22),
            numbers = listOf("0401000004", "0401000003")))
        assertEquals("luumu", repo.forNumber("0401000004")!!.color)
        repo.cleanUp()
        assertEquals(newer, open().forContact(1)!!.id)
        assertTrue(files("jpg").isEmpty())
        assertEquals(1, repo.exportRows().size)
        assertEquals(listOf("+358401000004", "+358401000003"), repo.exportRows().single().numbers)
    }

    @Test fun noDeletionOnUnavailableProviderAndNoLostCopyOnFailedSave() = runTest {
        val repo = open()
        val draft = draft()
        assertTrue(files("jpg").isEmpty())
        repo.save(1, "taivas", draft)
        val before = files("jpg").single()
        val key = data.data.first()[CallLookRepository.indexKey]
        data.beforeNextUpdate = { throw IOException("interrupted") }
        try {
            repo.save(1, "minttu", draft)
            fail()
        } catch (_: IOException) {}
        assertEquals(key, data.data.first()[CallLookRepository.indexKey])
        assertTrue(before.exists())
        assertEquals("taivas", open().forContact(1)!!.color)
        denied = true
        repo.cleanUp()
        assertNull(repo.forNumber("0401000002"))
        denied = false
        failed = true
        repo.cleanUp()
        assertTrue(before.exists())
        assertEquals(1, files("json").size)
        failed = false
        assertNotNull(repo.forContact(1)!!.picture)
        rows = emptyList()
        open().cleanUp()
        assertTrue(files("jpg").isEmpty())
        assertTrue(repo.exportRows().isEmpty())
    }

    @Test fun brokenOrMissingCopyRemovePictureDefaultAndMissingIndex() = runTest {
        val repo = open()
        data.edit { it[CallLookRepository.indexKey] = "deadbeef-0000-0000-0000-000000000000" }
        assertNull(repo.forContact(1))
        assertFalse(repo.save(1, "unknown", null))
        val draft = draft()
        repo.save(1, "metsa", draft)
        files("jpg").single().delete()
        assertNull(repo.forContact(1)!!.picture)
        repo.save(1, "meri", draft)
        files("jpg").single().writeText("broken")
        assertNull(repo.forContact(1)!!.picture)
        assertEquals("meri", repo.forContact(1)!!.color)
        repo.save(1, "meri", draft)
        val old = files("jpg").single()
        repo.save(1, "hiekka", draft)
        assertFalse(old.exists())
        repo.removePicture(1)
        assertEquals("hiekka", repo.forContact(1)!!.color)
        assertTrue(files("jpg").isEmpty())
        repo.save(1, null, draft)
        assertNotNull(repo.forContact(1)!!.picture)
        repo.reset(1)
        assertNull(repo.forContact(1))
        assertTrue(files("jpg").isEmpty())
    }

    @Test fun untrustedPictureSizeAndRealDimensionsAreCheckedBeforeCopy() {
        fun encoded(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
        assertNull(LookPicture.restore(encoded(source(1921, 16).readBytes())))
        assertNull(LookPicture.restore(encoded(ByteArray(512 * 1024 + 1))))
        assertNull(LookPicture.restore(encoded(source().readBytes().dropLast(2).toByteArray())))
        assertNull(LookPicture.restore(encoded("not a picture".toByteArray())))
    }

    @Test fun splitKeepsItsOwnIdentityAndDoesNotPaintEitherContact() = runTest {
        val repo = open()
        rows = listOf(first.copy(rawIds = listOf(11, 22)))
        repo.save(1, "meri", draft())
        rows = listOf(first, other)
        repo.cleanUp()
        assertNull(repo.forContact(1))
        assertNull(repo.forContact(2))
        assertEquals(1, files("jpg").size)
        repo.save(1, "minttu", null)
        assertEquals(1, files("jpg").size)
        assertEquals("minttu", repo.forContact(1)!!.color)
    }

    @Test fun restoreCountsSharedConflictingMissingAndUnusableRowsAndKeepsOtherLooks() = runTest {
        val repo = open()
        repo.save(1, "luumu", draft())
        repo.save(2, "taivas", null)
        val jpeg = Base64.getEncoder().encodeToString(draft().jpeg)
        val clean = BackupLook(listOf("+358401000002"), "minttu", 4, jpeg)
        val batch = listOf(clean, clean.copy(changed = 2), clean.copy(numbers = listOf("0409999999")),
            clean.copy(numbers = first.numbers + other.numbers), clean.copy(numbers = other.numbers, color = null, picture = "bad"))
        assertEquals(LookCounts(1, 4), repo.preview(batch))
        val old = files("jpg").single()
        repo.withRestore(batch) { index -> data.edit { it[CallLookRepository.indexKey] = index!! } }
        assertFalse(old.exists())
        assertEquals("taivas", open().forContact(2)!!.color)
        assertEquals("minttu", open().forContact(1)!!.color)
        assertNotNull(repo.forContact(1)!!.picture)
        repo.withRestore(listOf(clean.copy(picture = "../../x"))) { index ->
            data.edit { it[CallLookRepository.indexKey] = index!! }
        }
        assertEquals("minttu", repo.forContact(1)!!.color)
        assertNull(repo.forContact(1)!!.picture)
        rows = listOf(first, other.copy(numbers = first.numbers))
        assertEquals(LookCounts(0, 1), repo.preview(listOf(clean)))
        denied = true
        assertEquals(LookCounts(0, 5), repo.preview(batch))
    }

    @Test fun enforceCapacityAndKeepAllNumbersForAmbiguityBeforeLimitingStoredNumbers() = runTest {
        val repo = open()
        rows = (1L..501L).map { LookContact(it, "k$it", listOf(it), listOf("+358401" + it.toString().padStart(6, '0')), "Person") }
        val batch = rows.map { BackupLook(it.numbers, "meri", it.id) }
        repo.withRestore(batch.take(500)) { key -> data.edit { it[CallLookRepository.indexKey] = key!! } }
        assertEquals(500, repo.exportRows().size)
        assertFalse(repo.save(501, "meri", null))
        assertTrue(repo.save(1, "liuske", null))
        val many = (1..16).map { "+358402" + it.toString().padStart(6, '0') } + rows[1].numbers
        rows = listOf(rows.first().copy(numbers = many)) + rows.drop(1)
        assertTrue(repo.save(1, "laventeli", null))
        assertEquals(16, repo.exportRows().first { it.color == "laventeli" }.numbers.size)
        assertNull(repo.forNumber(rows[1].numbers.single()))
    }

    private fun source(w: Int = 80, h: Int = 48): File {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(w * h) { i ->
            if (w > 100) Color.rgb(i * 71 % 256, i * 41 % 256, i * 101 % 256)
            else intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)[(i % w * 2 / w) + 2 * (i / w * 2 / h)]
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return tmp.newFile().also { f ->
            f.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 98, it) }
            bitmap.recycle()
        }
    }

    private fun draft() = LookPicture.fromFile(source())!!

    @Test fun rejectInvalidAndScaleLargeImageToSrgbWithinBothLimits() {
        assertNull(LookPicture.fromFile(tmp.newFile().apply { writeText("not an image") }))
        val bytes = LookPicture.fromFile(source(3300, 1950))!!.jpeg
        assertTrue(bytes.size <= 512 * 1024)
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertTrue(maxOf(b.width, b.height) <= 1920)
        assertTrue(b.colorSpace!!.isSrgb)
        assertTrue(bytes[0] == (-1).toByte() && bytes[1].toInt() == -40)
        b.recycle()
    }

    @Test fun allExifOrientationsAndNoOriginalMetadata() {
        for (orientation in 1..8) {
            val f = source()
            ExifInterface(f).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                setAttribute(ExifInterface.TAG_MAKE, "PrivateCamera")
                saveAttributes()
            }
            val bytes = LookPicture.fromFile(f)!!.jpeg
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(orientation >= 5, b.height > b.width)
            val actual = b.getPixel(7, 7)
            val expected = listOf(Color.RED, Color.GREEN, Color.YELLOW, Color.BLUE,
                Color.RED, Color.BLUE, Color.YELLOW, Color.GREEN)[orientation - 1]
            for (shift in listOf(0, 8, 16)) {
                assertEquals("EXIF $orientation", (expected shr shift and 255).toDouble(),
                    (actual shr shift and 255).toDouble(), 35.0)
            }
            b.recycle()
            assertNull(ExifInterface(bytes.inputStream()).getAttribute(ExifInterface.TAG_MAKE))
        }
    }

    @Test fun deletedContactCannotGiveItsPictureToANamesake() = runTest {
        val repo = open { if (it.key == "old") 6L else null }
        rows = listOf(LookContact(5, "old", listOf(5), listOf("0405550001"), "Same name"))
        assertTrue(repo.save(5, "meri", draft()))
        val picture = files("jpg").single()
        rows = listOf(LookContact(6, "new", listOf(6), listOf("0405550002"), "Same name"))
        assertNull(repo.forNumber("+358405550002"))
        assertNull(repo.forContact(6))
        repo.cleanUp()
        assertFalse(picture.exists())
        assertTrue(open().exportRows().isEmpty())
        assertNull(open().forContact(6))
    }

    @Test fun recreatedContactWithOneCommonNumberKeepsTheLookAfterRefresh() = runTest {
        val repo = open { if (it.key == "old") 6L else null }
        rows = listOf(LookContact(5, "old", listOf(5), listOf("0405550001", "0405550002"), "Same name"))
        assertTrue(repo.save(5, "meri", draft()))
        val saved = repo.forContact(5)!!
        rows = listOf(LookContact(6, "new", listOf(6), listOf("0405550003", "+358405550002"), "Same name"))
        assertEquals(saved.id, repo.forNumber("0405550003")!!.id)
        assertEquals(saved.id, repo.forContact(6)!!.id)
        repo.cleanUp()
        // The new identity must now work without the provider's old-key fallback.
        val reopened = open().forContact(6)!!
        assertEquals(saved.id, reopened.id)
        assertNotNull(reopened.picture)
    }

    @Test fun saveReplacesTruncatedIndexOnlyAfterSuccessfulPublication() = runTest {
        val repo = open()
        assertTrue(repo.save(1, "meri", draft()))
        val damaged = files("json").single()
        val original = files("jpg").single()
        damaged.writeText("[{")
        assertNull(repo.forContact(1))
        assertNull(repo.forNumber("0401000002"))
        data.beforeNextUpdate = { throw IOException("publication failed") }
        try {
            repo.save(2, "minttu", null)
            fail()
        } catch (e: IOException) {
            assertEquals("publication failed", e.message)
        }
        assertTrue(damaged.exists() && original.exists())
        assertTrue(repo.save(2, "minttu", null))
        assertEquals("minttu", open().forContact(2)!!.color)
        assertEquals(1, files("json").size)
        assertFalse(damaged.exists())
        assertFalse(original.exists())
    }

    @Test fun removePictureAndResetCanReplaceAnInvalidIndexEntry() = runTest {
        val repo = open()
        for (removePicture in listOf(true, false)) {
            assertTrue(repo.save(1, "meri", draft()))
            val invalid = files("json").single()
            invalid.writeText(invalid.readText().replace("meri", "unknown"))
            assertNull(repo.forContact(1))
            assertTrue(if (removePicture) repo.removePicture(1) else repo.reset(1))
            assertFalse(invalid.exists())
            assertTrue(files("jpg").isEmpty())
            assertTrue(open().exportRows().isEmpty())
        }
    }
}
