// NEW: how long the harness holds what it records of a session (docs/specs/harness.md, decisions 5 and 12). A record
// leaves memory once its session has been quiet for an hour, since the disk has it, and what it says of the session
// leaves the disk once no request has used it for thirty days. A file is dated by its last use, not its last change: a
// session that goes on for weeks may write its record once, on its first turn. It is dated as it is read into memory,
// and at each cleaning while memory holds it.
package splice.harness.threads

import kotlinx.coroutines.CoroutineScope
import splice.core.util.Cancellables
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.storage.io.FilesListing
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** When one store of session records is cleaned, and what of it has gone unused. */
internal class RecordUpkeep(
    /** Where a cleaning runs, beside the turn that found it due. */
    val scope: CoroutineScope,
    private val clock: ElapsedClock,
    private val log: LogSink,
) {
    private val nextMs = AtomicLong(Long.MIN_VALUE)

    /** Whether the store is to be cleaned now: at its first use, then once an hour while it is used. */
    fun due(): Boolean {
        val now = clock()
        val next = nextMs.get()
        return now >= next && nextMs.compareAndSet(next, now + IDLE_MS)
    }

    fun nowMs(): Long = clock()

    /** Whether a record last used at [usedMs] has been quiet long enough to leave memory. */
    fun idle(usedMs: Long): Boolean = clock() - usedMs >= IDLE_MS

    /** Dates the record at [path], if there is one, by this use of it. */
    fun used(path: Path) {
        if (!Files.exists(path)) return
        val dated = Cancellables.runCatchingCancellable {
            Files.setLastModifiedTime(path, FileTime.from(Instant.now()))
        }
        HandledFailures.recordResult(dated, "harness.records.used", log)
    }

    /** The records in [dir] no request has used for [UNUSED_DAYS] days. */
    fun unusedIn(dir: Path): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return FilesListing.list(dir).filter { it.toString().endsWith(RECORD_SUFFIX) && unused(it) }
    }

    /** Whether no request has used the record at [path] for [UNUSED_DAYS] days. */
    fun unused(path: Path): Boolean =
        Files.getLastModifiedTime(path).toInstant().isBefore(Instant.now().minus(UNUSED_DAYS, ChronoUnit.DAYS))
}

/** why: a session quiet for an hour has let its provider's cache go, and reading one small file back costs its next
 *  request nothing beside that. */
private val IDLE_MS = TimeUnit.HOURS.toMillis(1)

/** why: Claude Code removes a session's transcript after thirty days by default, and nothing resumes it after that. */
private const val UNUSED_DAYS = 30L
internal const val RECORD_SUFFIX = ".json"
