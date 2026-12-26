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
        while (refused == null) {
            val segment = file.next() ?: break
            val key = SegmentKey(Utf8Digest().of(segment))
            refused = if (key.hash in stored) null else store.put(key.path, segment)
            if (refused == null) {
                stored += key.hash
                file.cut(key.hash, segment.size)
            }
        }
        return refused
    }
}

/** One growing file, and the segments cut from its start so far. */
private class JournalFile(private val file: Path) {
    private var end = 0L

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

    /** The next segment, whole lines alone; null until the file has grown by one. */
    fun next(): ByteArray? {
        if (Files.size(file) - end < JOURNAL_SEGMENT_BYTES) return null
        val bytes = read(JOURNAL_SEGMENT_BYTES)
        return bytes.copyOf(bytes.lastIndexOf('\n'.code.toByte()) + 1).takeIf { it.isNotEmpty() }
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
