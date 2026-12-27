package org.jarsi.arkphone.diagnostics

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** All access (including export, clear and marker allocation) belongs to one writer. */
internal class Journal(
    private val dir: File,
    private val counter: File,
    private val limit: Long = 2L * 1024 * 1024,
) : Closeable {
    private val files = List(6) { File(dir, "events-$it.jsonl") }
    private var out: FileOutputStream? = null
    private var size = 0L

    private fun open(): FileOutputStream {
        check(dir.isDirectory || dir.mkdirs())
        val file = files.first()
        RandomAccessFile(file, "rw").use { f ->
            var end = f.length()
            if (end > limit) end = limit
            // A killed process may leave an incomplete UTF-8 line.
            val buffer = ByteArray(4096)
            while (end > 0) {
                val count = minOf(end, buffer.size.toLong()).toInt()
                end -= count
                f.seek(end)
                f.readFully(buffer, 0, count)
                val newline = (count - 1 downTo 0).firstOrNull { buffer[it] == 10.toByte() }
                if (newline != null) {
                    end += newline + 1
                    break
                }
            }
            if (end != f.length()) f.setLength(end)
            size = end
        }
        return FileOutputStream(file, true).also { out = it }
    }

    fun append(line: String) {
        val bytes = (line + "\n").toByteArray()
        require(bytes.size <= limit)
        if (out == null) open()
        if (size + bytes.size > limit) {
            close()
            for (i in files.lastIndex downTo 1) {
                val older = files[i - 1]
                if (older.exists()) Files.move(older.toPath(), files[i].toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        (out ?: open()).write(bytes)
        size += bytes.size
    }

    fun sync() { out?.fd?.sync() }

    override fun close() {
        val stream = out ?: return
        out = null
        stream.use { it.fd.sync() }
    }

    fun reserveMarker(): Long {
        val next = if (counter.exists()) Math.addExact(counter.readText().trim().toLong(), 1L) else 1L
        val tmp = File(counter.parentFile, counter.name + ".tmp")
        FileOutputStream(tmp).use {
            it.write(next.toString().toByteArray())
            it.fd.sync()
        }
        Files.move(tmp.toPath(), counter.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return next
    }

    fun clear() {
        close()
        for (file in files) check(!file.exists() || file.delete())
    }

    /** Pin a snapshot on the writer, compress it off the writer. */
    fun snapshot(): List<Pair<String, ByteArray>> {
        close()
        return files.asReversed().filter { it.isFile }.map { it.name to it.readBytes() }
    }
}

internal fun writeArchive(snapshot: List<Pair<String, ByteArray>>, target: File) {
    ZipOutputStream(target.outputStream().buffered()).use { zip ->
        for ((name, data) in snapshot) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(data)
            zip.closeEntry()
        }
    }
}

/** No disk I/O or waiting for the writer on a call path. The crash barrier is bounded. */
internal class EventWriter(
    private val openJournal: () -> Journal?,
    private val header: String,
    private val mirror: (String) -> Unit,
    private val onSync: () -> Unit = {},
    private val onLoss: (Long) -> String = { """{"lost":$it}""" },
    private val failed: () -> Unit = {},
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : Closeable {
    private val work = LinkedBlockingDeque<() -> Unit>(2048)
    private val lost = AtomicLong()
    @Volatile private var running = true
    private var dirty = false
    private var journal: Journal? = null
    private var retryAtMs = Long.MIN_VALUE

    init {
        work.add { current() }
    }

    private val thread = Thread(::consume, "ArkJournal").apply { isDaemon = true; start() }

    // Only the writer touches storage. A boot-time failure must not disable later events.
    private fun current(): Journal? {
        journal?.let { return it }
        val now = nowMs()
        if (now < retryAtMs) return null
        retryAtMs = now + 5_000
        val store = openJournal() ?: run {
            failed()
            return null
        }
        writeHeader(store)
        return store
    }

    private fun writeHeader(store: Journal) {
        try {
            store.append(header)
            store.sync()
        } catch (e: Exception) {
            runCatching { store.close() }
            throw e
        }
        journal = store
        dirty = false
        mirror(header)
    }

    private fun consume() {
        var next = System.nanoTime()
        while (running || work.isNotEmpty()) {
            try {
                val item = if (!dirty) work.poll(250, TimeUnit.MILLISECONDS)
                    else work.poll((next - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                val clean = !dirty
                item?.invoke()
                val missed = lost.getAndSet(0)
                if (missed > 0) append(onLoss(missed))
                if (dirty && clean) next = System.nanoTime() + 250_000_000L
                if (dirty && System.nanoTime() >= next) sync()
            } catch (_: Exception) {
                runCatching { journal?.close() }
                dirty = false
                failed()
            }
        }
        runCatching { journal?.close() }
    }

    private fun append(line: String) {
        val store = current() ?: return
        mirror(line)
        store.append(line)
        dirty = true
    }

    private fun sync() {
        journal?.sync()
        dirty = false
        onSync()
    }

    fun offer(line: String) {
        if (!work.offer { append(line) }) lost.incrementAndGet()
    }

    fun crash(line: String) {
        val done = CountDownLatch(1)
        val flush = {
            try {
                append(line)
                sync()
            } finally { done.countDown() }
        }
        if (Thread.currentThread() === thread) flush()
        else {
            // Drain the pending tail in normal operation. Under pressure prioritise the crash.
            if (work.size > 64) {
                if (!work.offerFirst(flush, 100, TimeUnit.MILLISECONDS)) return
            } else if (!work.offer(flush, 100, TimeUnit.MILLISECONDS)) return
            done.await(800, TimeUnit.MILLISECONDS)
        }
    }

    /** Called only by the settings screen on a background dispatcher. */
    fun <T> submit(task: Journal.() -> T): T {
        val result = java.util.concurrent.CompletableFuture<T>()
        check(work.offer {
            try {
                result.complete(checkNotNull(current()).task())
            } catch (e: Exception) {
                result.completeExceptionally(e)
            }
        })
        return result.get(5, TimeUnit.SECONDS)
    }

    // Clear and restore the original process identity in the same queue item.
    fun clearLog() = submit {
        clear()
        journal = null
        writeHeader(this)
    }

    fun mark(line: (Long) -> String): Long = submit {
        val number = reserveMarker()
        this@EventWriter.append(line(number))
        this@EventWriter.sync()
        number
    }

    override fun close() {
        running = false
        thread.join(1000)
    }
}
