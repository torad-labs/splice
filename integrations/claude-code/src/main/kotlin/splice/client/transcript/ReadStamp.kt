// NEW: Dec 29, 2026 — what tells a held read of a transcript that the file is still the one it read. The tail, the title
// and the sent texts each keep their own cache, and each had its own copy of this value and of the stat behind it.
package splice.client.transcript

import splice.storage.io.FileIdentity
import splice.storage.io.FileStat
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** A transcript as one stat saw it: its size, when it was last modified, and which file it is. */
internal data class ReadStamp(val size: Long, val modified: FileTime, val identity: FileIdentity?)

/** One stat of a transcript, asked for what its [stamp] holds. */
internal class ReadStat(file: Path) {
    private val stat = FileStat(file, "size,lastModifiedTime")

    val stamp = ReadStamp(stat["size"] as Long, stat["lastModifiedTime"] as FileTime, stat.identity)
}
