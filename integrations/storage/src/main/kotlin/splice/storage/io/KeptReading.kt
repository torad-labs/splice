// NEW: Dec 22, 2026 — one file's reading, kept until the file changes. The daemon parsed `~/.claude.json`, 1.3 MB on
// the operator's machine, about 200 times a minute, while Claude Code replaced it about once a minute.
package splice.storage.io

import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** What a caller takes from a file it reads. */
public fun interface FileReading<T> {
    public operator fun invoke(file: Path): T
}

/**
 * What [reading] took from [file], taken again only once the file has changed. Every call stats the file, so an edit, a
 * replacement or a permission withdrawn takes effect on the next call; no time limit stands in for that. A reading that
 * throws is not kept. Whatever [reading] returns stays in memory, so it should return only what the caller needs.
 */
public class KeptReading<T>(private val file: Path, private val reading: FileReading<T>) {
    private data class Stamp(
        val size: Long,
        val modified: FileTime,
        val changed: FileTime?,
        val identity: FileIdentity?,
    )

    private data class Held<T>(val stamp: Stamp, val value: T)

    @Volatile
    private var held: Held<T>? = null

    /** The reading of the file as it is now; throws what the stat or [reading] throws. */
    public fun current(): T {
        // The stat comes first: content that changes before it is read is kept under the older stamp, which the next
        // call no longer finds.
        val stat = FileStat(file, "size,lastModifiedTime")
        val stamp = Stamp(stat["size"] as Long, stat["lastModifiedTime"] as FileTime, stat.changed, stat.identity)
        held?.takeIf { it.stamp == stamp }?.let { return it.value }
        return reading(file).also { held = Held(stamp, it) }
    }
}
