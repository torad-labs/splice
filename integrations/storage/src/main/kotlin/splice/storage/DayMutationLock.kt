// NEW: V4-457 bounded cross-process exclusion for day index, companion and purge mutations.
package splice.storage

import splice.core.util.HandledFailures
import splice.core.util.LogSink
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

// why: day telemetry cannot park the shared file lane behind a wedged process indefinitely.
private const val DAY_MUTATION_WAIT_MS = 1_000L

internal const val DAY_LOCK_SUFFIX: String = ".days.lock"

// why: a ten-millisecond poll bounds cross-process contention overhead.
private const val DAY_MUTATION_POLL_MS = 10L

// Shared only by lock instances entering on the same thread; empty ownership retains no directory paths.
private val enteredDayLocks = ThreadLocal.withInitial { HashSet<Path>() }

// This process's turn at each lock file. Linux keeps a file lock per process and drops it when any channel of the
// file closes, so a thread that waits must not open the file while another holds its lock.
private val dayLockTurns = ConcurrentHashMap<Path, ReentrantLock>()

/** One operation published under the directory-wide day mutation fence. */
public fun interface DayDirectoryAction<T> {
    public operator fun invoke(): T
}

/** A shared body budget takes this fence before every per-head lock and keeps it through index publication. */
internal class DayDirectoryLock(dir: Path) {
    private val shared = DayMutationLock(dir, "directory", directory = null)

    public fun <T> withLock(action: DayDirectoryAction<T>): T = shared.withLock { action() }
}

/** Stable directory and store locks, never removed by a day purge, so waiting processes share their inode. */
internal class DayMutationLock(
    private val dir: Path,
    private val prefix: String,
    private val directory: DayDirectoryLock? = DayDirectoryLock(dir),
) {
    inline fun <T> withLock(crossinline action: () -> T): T {
        val shared = directory
        return if (shared == null) withStoreLock(action) else shared.withLock { withStoreLock(action) }
    }

    private inline fun <T> withStoreLock(action: () -> T): T {
        if (Files.isSymbolicLink(dir)) throw IOException("day directory is a symlink: $dir")
        val file = directoryOnDisk().resolve("$prefix$DAY_LOCK_SUFFIX")
        val entered = enteredDayLocks.get()
        if (file in entered) return action()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DAY_MUTATION_WAIT_MS)
        val turn = dayLockTurns.computeIfAbsent(file) { ReentrantLock() }
        if (!turn.tryLock(DAY_MUTATION_WAIT_MS, TimeUnit.MILLISECONDS)) throw timedOut(file)
        return AutoCloseable(turn::unlock).use {
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                .use { channel -> acquire(channel, file, deadline).use { entering(entered, file, action) } }
        }
    }

    private inline fun <T> entering(entered: MutableSet<Path>, file: Path, action: () -> T): T {
        entered.add(file)
        try {
            return action()
        } finally {
            entered.remove(file)
            if (entered.isEmpty()) enteredDayLocks.remove()
        }
    }

    /** The directory the filesystem finds at [dir], so that every spelling of it takes one lock. One the filesystem
     *  cannot resolve, through a name that is not there, is the directory its text names. */
    private fun directoryOnDisk(): Path {
        val named = dir.toAbsolutePath().normalize()
        return resolved(dir) ?: resolved(named) ?: named
    }

    private fun resolved(path: Path): Path? = try {
        path.toRealPath()
    } catch (failure: IOException) {
        HandledFailures.record("day_mutation_lock.resolve_directory", failure, LogSink {})
        null
    }

    private fun acquire(channel: FileChannel, file: Path, deadline: Long): FileLock {
        while (true) {
            channel.tryLock()?.let { return it }
            if (System.nanoTime() >= deadline) throw timedOut(file)
            Thread.sleep(DAY_MUTATION_POLL_MS)
        }
    }

    private fun timedOut(file: Path) = IOException("day mutation lock timed out: $file")
}
