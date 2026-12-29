// NEW: server mode (docs/specs/server-mode.md, F14). The state files that only grow (the usage ledger, the audit logs,
// the cost meters), as backups carry them. Each file's whole lines are cut into segments of a few megabytes, and a
// segment, which never changes again, is stored once under the SHA-256 of its bytes. A snapshot names a file's segments
// and holds only the lines after the last of them, so its size does not grow with the server's history.
package splice.server.backup

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.util.Utf8Digest
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

// why: a segment uploads well inside a bucket PUT's minute, and a snapshot carries less than one for each file.
private const val JOURNAL_SEGMENT_BYTES = 8 * 1024 * 1024

// why: a line end is looked for past a segment's bytes only under a line longer than one; 64 KiB at a time reads it
// without holding the line.
private const val JOURNAL_SCAN_BYTES = 64 * 1024

// The byte a line ends with, `\n`.
private const val JOURNAL_LINE_END: Byte = 10

/** Where the segment whose bytes hash to [hash] is stored. */
internal data class SegmentKey(val hash: String) {
    val path: String get() = "splice-state/segments/$hash.jsonl"

    /** Whether [bytes] are the segment stored here. */
    fun holds(bytes: ByteArray): Boolean = Utf8Digest().of(bytes) == hash
}

internal class BackupJournals(
    private val folder: Path,
    private val io: CoroutineDispatcher,
    /** The hashes of the segments the store's newest snapshot names, which are stored already. */
    stored: Set<String>,
) {
    private val stored = stored.toMutableSet()
    private val files = journalStateFiles.associateWith { JournalFile(folder.resolve(it)) }

    /** Every segment of each file, by the file's name, oldest first. */
    fun segments(): Map<String, List<String>> = files.mapValues { it.value.segments }.filterValues { it.isNotEmpty() }

    /** What the file [name] holds after its last segment. */
    fun tail(name: String): String = String(files.getValue(name).tail(), Charsets.UTF_8)

    /** Puts every segment the files have grown since the last snapshot in [store]; why one could not be, or null. */
    suspend fun store(store: SnapshotTarget): String? = withContext(io) {
        files.values.filter(JournalFile::present).firstNotNullOfOrNull { storeNew(it, store) }
    }

    private suspend fun storeNew(file: JournalFile, store: SnapshotTarget): String? {
        var refused: String? = null
        var more = true
        while (more && refused == null) {
            when (val cut = file.next()) {
                JournalCut.NotYet -> more = false
                JournalCut.Unended -> refused = unended(file)
                is JournalCut.Segment -> refused = put(file, store, cut.bytes)
            }
        }
        return refused
    }

    private fun unended(file: JournalFile): String =
        "${file.name} holds more than $JOURNAL_SEGMENT_BYTES bytes after its last line end and no line end after " +
            "them; it is backed up once that line ends"

    private suspend fun put(file: JournalFile, store: SnapshotTarget, segment: ByteArray): String? {
        val key = SegmentKey(Utf8Digest().of(segment))
        val refused = if (key.hash in stored) null else store.put(key.path, segment)
        if (refused == null) {
            stored += key.hash
            file.cut(key.hash, segment.size)
        }
        return refused
    }
}

/** What a growing file has to cut next. */
private sealed class JournalCut {
    /** Whole lines, [bytes] of them. */
    class Segment(val bytes: ByteArray) : JournalCut()

    /** The file has not grown by a segment. */
    data object NotYet : JournalCut()

    /** More than a segment follows the file's last line end, and no line end follows that. */
    data object Unended : JournalCut()
}

/** One growing file, and the segments cut from its start so far. */
private class JournalFile(private val file: Path) {
    private var end = 0L

    val name: String get() = file.fileName.toString()

    var segments: List<String> = emptyList()
        private set

    /** Whether the file is there. One that is gone, or shorter than its segments, was deleted and starts again. */
    fun present(): Boolean {
        val there = Files.isRegularFile(file)
        if (!there || Files.size(file) < end) {
            end = 0L
            segments = emptyList()
        }
        return there
    }

    /** The next segment, whole lines alone. A line longer than a segment is a segment of its own, once its end is
     *  written: until then nothing says the line will stay as it is. */
    fun next(): JournalCut {
        if (Files.size(file) - end < JOURNAL_SEGMENT_BYTES) return JournalCut.NotYet
        val window = read(JOURNAL_SEGMENT_BYTES)
        val whole = window.lastIndexOf(JOURNAL_LINE_END) + 1
        if (whole > 0) return JournalCut.Segment(window.copyOf(whole))
        val lineEnd = lineEndFrom(end + window.size) ?: return JournalCut.Unended
        return JournalCut.Segment(read(Math.toIntExact(lineEnd + 1 - end)))
    }

    /** Where the first line end at or after [from] is, or null when the file has none there. */
    private fun lineEndFrom(from: Long): Long? = FileChannel.open(file, READ).use { channel ->
        channel.position(from)
        val bytes = ByteBuffer.allocate(JOURNAL_SCAN_BYTES)
        var at = from
        var lineEnd: Long? = null
        while (lineEnd == null && channel.read(bytes) >= 0) {
            bytes.flip()
            lineEnd = (0 until bytes.limit()).firstOrNull { bytes.get(it) == JOURNAL_LINE_END }?.let { at + it }
            at += bytes.limit()
            bytes.clear()
        }
        lineEnd
    }

    fun cut(hash: String, bytes: Int) {
        segments = segments + hash
        end += bytes
    }

    fun tail(): ByteArray = read((Files.size(file) - end).toInt())

    private fun read(count: Int): ByteArray {
        val bytes = ByteBuffer.allocate(count)
        FileChannel.open(file, READ).use { channel ->
            channel.position(end)
            var more = true
            while (more && bytes.hasRemaining()) more = channel.read(bytes) >= 0
        }
        return bytes.array().copyOf(bytes.position())
    }
}
