package splice.head.perf

import splice.storage.io.JSONL_LOCK_SUFFIX
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** One retained segment as it was when last listed or written. */
internal data class EvidenceSegment(val file: Path, val bytes: Long, val modifiedMs: Long)

/**
 * The retained segments, oldest write first, as the file lane last listed or wrote them.
 *
 * An append takes their number, size and age from here: listing the folder for every line was most of what a line cost
 * (Dec 24, 2026). A retiring daemon can still write beside this one. Its changes are seen at the next listing, which
 * every new segment and every coverage checkpoint makes.
 */
internal class RequestEvidenceSegments(private val directory: Path) {
    private val known = LinkedHashMap<Path, EvidenceSegment>()

    val files: List<Path> get() = known.keys.toList()
    val count: Int get() = known.size
    val bytes: Long get() = known.values.sumOf { it.bytes }
    val oldest: EvidenceSegment? get() = known.values.firstOrNull()

    /** Lists the folder again, for what a retiring daemon or a person changed in it. */
    fun refresh() {
        val found = Files.newDirectoryStream(directory).use { entries ->
            entries.asSequence().filter { RequestEvidenceFormat.isSegment(it.fileName.toString()) }
                .take(RequestEvidenceProofFormat.MAX_PROOF_PREFIXES + 1)
                .map(::read)
                .toList()
        }
        if (found.size > RequestEvidenceProofFormat.MAX_PROOF_PREFIXES) {
            throw IOException("request evidence segment bound exceeded")
        }
        known.clear()
        found.sortedBy { it.modifiedMs }.forEach { known[it.file] = it }
    }

    /** [file] was just appended to, so it is the newest now. */
    fun wrote(file: Path) {
        known.remove(file)
        known[file] = read(file)
    }

    /** Deletes [file] and its lock. A retiring daemon may have deleted them since the last listing. */
    fun delete(file: Path) {
        Files.deleteIfExists(file)
        Files.deleteIfExists(file.resolveSibling("${file.fileName}$JSONL_LOCK_SUFFIX"))
        known.remove(file)
    }

    private fun read(file: Path): EvidenceSegment {
        val attributes = Files.readAttributes(file, "isRegularFile,size,lastModifiedTime", LinkOption.NOFOLLOW_LINKS)
        if (attributes["isRegularFile"] != true) throw IOException("invalid evidence segment")
        val bytes = attributes["size"] as? Long ?: error("missing segment size")
        val modified = attributes["lastModifiedTime"] as? FileTime ?: error("missing segment modification time")
        return EvidenceSegment(file, bytes, modified.toMillis())
    }
}
