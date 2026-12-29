// NEW: Oct 10, 2026 — the files of one store directory that are older than a moment, counted and removed.
//
// Settings > Your data lists stores it could not count or delete: reasoning kept between turns, code mode
// work, compaction summaries. Each is a directory of files its store writes and reads whole, so "older than
// the cut" is a question about a file's last write, and this answers it for all of them in one place rather
// than three directory walks that drift apart.
//
// A FILE'S LAST WRITE IS ITS LAST ACTIVITY. The reasoning and code-mode files are appended to for as long as
// their conversation lives and the compaction summary is written once, so the newest write is when anyone last
// used it. Resumability is not the test: nearly everything is resumable while its file exists.
//
// WHAT A MISSING DIRECTORY MEANS. A store that never wrote has no directory, and that is zero bytes, never a
// failure: an install that does not use code mode must not read "could not count" on a row it does not have.
// A directory that exists and cannot be walked IS a failure and throws, so a count is never a guess.
//
// Only regular files directly under [root] or below it are counted; a symbolic link is neither followed nor
// removed, because a cut that deleted what a link pointed at would delete outside the store.
package splice.storage.io

import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** When a file was last used, in epoch milliseconds. */
public fun interface FileStamp {
    public operator fun invoke(file: Path): Long
}

/** The files under [root] last written before a moment. [stamp] defaults to the file's own last write. */
public class AgedFiles(
    private val root: Path,
    private val stamp: FileStamp = FileStamp { Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toMillis() },
) {
    /** How many files [root] holds, their bytes, and the oldest last write (null when it holds none). */
    public fun census(): Census {
        val files = older(Long.MAX_VALUE)
        return Census(files.size.toLong(), files.sumOf { it.bytes }, files.minOfOrNull { it.stampMs })
    }

    /** What [census] counts. */
    public data class Census(val files: Long, val bytes: Long, val oldestMs: Long?)

    /** Removes every file last written before [momentMs] and returns the bytes it freed. A file that is gone by
     *  the time it is reached is already what was asked for, so it is not a failure. */
    public fun deleteBefore(momentMs: Long): Long {
        return older(momentMs).filter { Files.deleteIfExists(it.path) }.sumOf { it.bytes }
    }

    private fun older(momentMs: Long): List<AgedFile> {
        val visit = OlderFiles(stamp, momentMs)
        try {
            Files.walkFileTree(root, visit)
        } catch (failure: IOException) {
            throw IOException("cannot read $root: ${SafeFailureText.render(failure)}", failure)
        }
        return visit.found
    }
}

/** One file as the walk found it. */
private data class AgedFile(val path: Path, val bytes: Long, val stampMs: Long)

/** Collects the files stamped before [momentMs]. What is gone when the walk reaches it, the store's own folder
 *  included, is passed over alone; anything else that cannot be read ends the walk. */
private class OlderFiles(private val stamp: FileStamp, private val momentMs: Long) : SimpleFileVisitor<Path>() {
    val found = ArrayList<AgedFile>()

    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
        if (!attrs.isRegularFile || file.fileName.toString().startsWith(".")) return FileVisitResult.CONTINUE
        return try {
            val at = stamp(file)
            if (at < momentMs) found += AgedFile(file, attrs.size(), at)
            FileVisitResult.CONTINUE
        } catch (failure: NoSuchFileException) {
            passed(failure)
        }
    }

    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = passed(exc)

    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult =
        if (exc == null) FileVisitResult.CONTINUE else passed(exc)

    private fun passed(failure: IOException): FileVisitResult {
        if (failure !is NoSuchFileException) throw failure
        HandledFailures.record("aged_files.vanished", failure, LogSink {})
        return FileVisitResult.CONTINUE
    }
}
