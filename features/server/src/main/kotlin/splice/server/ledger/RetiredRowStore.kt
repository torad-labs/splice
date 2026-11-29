package splice.server.ledger

import splice.core.util.JsonlForce
import splice.core.util.JsonlSink
import splice.core.util.SecureFile
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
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

/** The canonical journal serves both current and retired processes; nobody copies rows into a second file. */
internal class RetiredRowStore(private val file: Path) {
    private var cursor = 0L
    private var inspected = 0L

    /** A completed append whose force or close failed is forced again, not appended again. */
    fun write(row: PendingUsageRow): Unit = locked {
        if (row.written) {
            FileChannel.open(file, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        } else {
            append(row)
        }
    }

    private fun append(row: PendingUsageRow) {
        val before = length()
        try {
            val force = JsonlForce { _, channel ->
                row.written = true
                channel.force(true)
            }
            JsonlSink.appendLine(file, row.line, Long.MAX_VALUE, force = force)
        } catch (failure: IOException) {
            // Otherwise a full JSON object missing only LF could become a second row when JsonlSink heals it.
            if (!row.written && length() > before) {
                FileChannel.open(file, WRITE, NOFOLLOW_LINKS).use { it.truncate(before) }
            }
            throw failure
        }
    }

    /** One stat when unchanged. Only new bytes are read, and only newline-terminated rows advance the cursor. */
    fun follow(accept: UsageLine) {
        if (length() == inspected) return
        val end = locked { length() }
        if (end < inspected) throw IOException("the usage journal was truncated while serving")
        if (end > inspected) readFromCursor(end, accept)
        inspected = end
    }

    /** The writer lock captures an immutable prefix; folding it doesn't block another worker's append. */
    private fun readFromCursor(end: Long, accept: UsageLine) {
        val input = FileChannel.open(file, READ, NOFOLLOW_LINKS).position(cursor)
        BufferedInputStream(Channels.newInputStream(input)).use { stream ->
            val line = ByteArrayOutputStream()
            var position = cursor
            while (position < end) {
                val byte = stream.read()
                if (byte < 0) throw IOException("the usage journal ended before its recorded offset")
                position++
                if (byte == '\n'.code) {
                    accept(line.toString(Charsets.UTF_8))
                    cursor = position
                    line.reset()
                } else {
                    line.write(byte)
                }
            }
        }
    }

    private fun length(): Long = try {
        Files.size(file)
    } catch (_: NoSuchFileException) {
        0L
    }

    private inline fun <T> locked(work: () -> T): T = synchronized(UsageFileLock) {
        UsageFileLock.open(file).use { opened -> opened.lock().use { work() } }
    }
}

internal fun interface UsageLine {
    operator fun invoke(line: String)
}

internal data class PendingUsageRow(val line: String, var written: Boolean = false)

/** JsonlSink can degrade to an unlocked append for telemetry. A turn's forced append and its recovery
 *  must stay exclusive, and the JVM monitor also serializes access by multiple ledger instances. */
private object UsageFileLock {
    private val options = setOf<OpenOption>(CREATE, WRITE, NOFOLLOW_LINKS)

    fun open(file: Path): FileChannel {
        val path = file.resolveSibling("${file.fileName}.writers.lock")
        val mode = SecureFile.CREATE_0600
        return if (mode == null) FileChannel.open(path, options) else FileChannel.open(path, options, mode)
    }
}
