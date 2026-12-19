// Wave 6: the unreadable-file guard, split out of EconomicsStore.
package splice.head.usage

import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * The file the load could not read (unreadable, corrupt or past the cap): history this store cannot see, so
 * the first write moves it to a sibling rather than replacing it, ConfigService's rule for a file it cannot
 * read (unknown state is not overwritten).
 */
internal class UnreadableFileGuard(private val file: Path, private val clock: WallClock, private val log: LogSink) {
    /** Set by the load; cleared once the file is aside or gone. */
    @Volatile
    var found = false

    /** Under the store's write lock, before a write. A move that fails throws, so the write it guards does not
     *  happen; the hours stay in memory and the next flush tries both again. A file already gone has nothing
     *  left to keep. */
    fun keepAside() {
        if (!found) return
        val aside = file.resolveSibling("${file.fileName}.unreadable-${clock()}")
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.move(file, aside)
                log("[economics] the unreadable $file is kept as $aside; a new file takes its place\n")
            } catch (failure: java.nio.file.NoSuchFileException) {
                HandledFailures.record("economics_store.keep_aside", failure, LogSink {})
            }
        }
        found = false
    }
}
