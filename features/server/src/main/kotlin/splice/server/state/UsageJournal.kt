package splice.server.state

import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** One journal for both current and retiring workers. Its append, repair and snapshot all use the same writer lock. */
internal class UsageJournal(private val file: Path) {
    private var cursor = 0L

    fun write(row: PendingUsageRow): Unit = locked {
        openWritable(file, journalOptions).use { channel ->
            if (row.written) channel.force(true) else append(channel, row)
        }
    }

    private fun append(channel: FileChannel, row: PendingUsageRow) {
        val start = completeEnd(channel)
        channel.truncate(start).position(start)
        try {
            val bytes = ByteBuffer.wrap((row.line + '\n').toByteArray(Charsets.UTF_8))
            while (bytes.hasRemaining()) channel.write(bytes)
            row.written = true
            channel.force(true)
        } catch (failure: IOException) {
            // If force failed and the append cannot be undone, retry force rather than append a duplicate.
            try {
                channel.truncate(start)
                row.written = false
            } catch (repair: IOException) {
                failure.addSuppressed(repair)
            }
            throw failure
        }
    }

    /** Makes this file anew of [parts], each written before the next is asked for, so a journal of any length is never
     *  whole in memory. A backup's restore calls it before any worker opens the journal, so it takes no lock. */
    fun restore(parts: Sequence<ByteArray>) {
        Files.deleteIfExists(file)
        openWritable(file, journalOptions).use { channel ->
            for (part in parts) {
                val bytes = ByteBuffer.wrap(part)
                while (bytes.hasRemaining()) channel.write(bytes)
            }
            channel.force(true)
        }
    }

    /** One stat when unchanged. A torn tail is outside the immutable prefix and may be replaced at the same size.
     *  [accept] is given each line and where it lies in the file. */
    inline fun follow(accept: (String, JournalSpan) -> Unit) {
        if (length() == cursor) return
        val end = snapshotEnd()
        if (end < cursor) throw IOException("the usage journal was truncated while serving")
        // The writer lock captured an immutable prefix; folding it doesn't block another worker's append.
        if (end > cursor) {
            read(JournalSpan(cursor, end)) { line, at ->
                accept(line, at)
                cursor = at.end
            }
        }
    }

    private fun snapshotEnd(): Long = locked {
        FileChannel.open(file, READ, NOFOLLOW_LINKS).use(::completeEnd)
    }

    private fun completeEnd(channel: FileChannel): Long {
        var end = channel.size()
        if (end == 0L) return 0L
        val tail = ByteBuffer.allocate(JOURNAL_TAIL_CHUNK_BYTES)
        while (end > 0L) {
            val start = (end - tail.capacity()).coerceAtLeast(0L)
            tail.clear()
            tail.limit((end - start).toInt())
            channel.position(start)
            while (tail.hasRemaining()) {
                if (channel.read(tail) < 0) throw IOException("the usage journal ended during tail inspection")
            }
            for (index in tail.position() - 1 downTo 0) {
                if (tail.get(index) == '\n'.code.toByte()) return start + index + 1
            }
            end = start
        }
        return 0L
    }

    /** Each whole line of [span], which [follow] gave: committed rows never change. */
    inline fun read(span: JournalSpan, accept: (String, JournalSpan) -> Unit) {
        val input = FileChannel.open(file, READ, NOFOLLOW_LINKS).position(span.start)
        BufferedInputStream(Channels.newInputStream(input)).use { stream ->
            val line = ByteArrayOutputStream()
            var position = span.start
            var start = position
            while (position < span.end) {
                val byte = stream.read()
                if (byte < 0) throw IOException("the usage journal ended before its recorded offset")
                position++
                if (byte == '\n'.code) {
                    accept(line.toString(Charsets.UTF_8), JournalSpan(start, position))
                    start = position
                    line.reset()
                } else {
                    line.write(byte)
                }
            }
        }
    }

    private fun length(): Long {
        if (!Files.exists(file)) return 0L
        return try {
            Files.size(file)
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("usage_journal.length_absent", failure)
            0L
        }
    }

    private inline fun <T> locked(work: () -> T): T = synchronized(UsageJournalLock) {
        val path = file.resolveSibling("${file.fileName}.writers.lock")
        openWritable(path, lockOptions).use { opened ->
            opened.lock().use { work() }
        }
    }

    private fun openWritable(path: Path, options: Set<OpenOption>): FileChannel {
        val mode = SecureFile.CREATE_0600
        return if (mode == null) FileChannel.open(path, options) else FileChannel.open(path, options, mode)
    }
}

/** Whole lines of the journal, from the byte [start] up to [end]. */
internal data class JournalSpan(val start: Long, val end: Long)

internal data class PendingUsageRow(val line: String, var written: Boolean = false)

// FileLock excludes other processes; the monitor also excludes other journal instances in this JVM.
private object UsageJournalLock

private val journalOptions = setOf<OpenOption>(CREATE, READ, WRITE, NOFOLLOW_LINKS)
private val lockOptions = setOf<OpenOption>(CREATE, WRITE, NOFOLLOW_LINKS)

// why: A journal with a torn tail is searched backward one small block at a time, not loaded in full.
private const val JOURNAL_TAIL_CHUNK_BYTES = 4096
