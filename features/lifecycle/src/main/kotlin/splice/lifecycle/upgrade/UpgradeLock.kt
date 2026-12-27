// NEW: v0.4.0 FEATURES.md §5 — one `splice upgrade` at a time per install: two runs interleave their
// pointer flips and the prune of releases/ (review 2026-09-14: the prune list of one run could name
// the release the other was activating). An OS file lock under releases/, gone with the process
// however it ends; a second run queues before it fetches anything. Split from UpgradeCommand.kt
// (concentration, 2026-09-14).
// install.sh writes the same live jar, launcher and release links, so it takes this very lock: a POSIX record lock on
// the whole file, which is what FileChannel.lock takes, held for it by a small perl process (install.sh, take_lock).
// Keep the file name and the kind of lock; changing either lets an install and an upgrade write at once.
package splice.lifecycle.upgrade

import splice.core.util.HandledFailures
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

private const val LOCK_FILE = ".upgrade.lock"

// All handles for one file share the same JVM writer before taking its process lock.
private val releaseWriters = ConcurrentHashMap<Path, ReentrantLock>()

/** A change to the installed release or its companion bundle, serialized per destination. */
internal fun interface ReleaseMutation<T : Any> {
    operator fun invoke(): T
}

/** The upgrade or rollback that runs under the lock; true when it activated what it set out to. */
internal fun interface UpgradeRun {
    operator fun invoke(): Upgraded<Boolean>
}

internal class UpgradeLock(private val layout: UpgradeLayout) {
    private val lock = ReleaseLock(layout.releases.resolve(LOCK_FILE))

    fun held(rollback: Boolean, run: UpgradeRun): Upgraded<Boolean> {
        val previous = if (rollback) layout.pointedVersion(layout.previous) else null
        return lock.held {
            when {
                !rollback -> run()
                previous != null && layout.installedVersion() == previous -> Upgraded.Ok(true)
                previous == layout.pointedVersion(layout.previous) -> run()
                else -> Upgraded.Refused(
                    "The previous release changed. Check the new rollback target before proceeding.",
                )
            }
        } ?: Upgraded.Refused("This process already owns the release lock at ${lock.path}.")
    }
}

/** A process lock spans every descriptor for the same inode. Wait locally BEFORE opening the file:
 * closing even a second descriptor can release the first writer's POSIX lock. */
internal class ReleaseLock(val path: Path) {
    fun <T : Any> held(run: ReleaseMutation<T>): T? {
        Files.createDirectories(path.parent)
        val canonical = path.parent.toRealPath().resolve(path.fileName)
        val local = releaseWriters.computeIfAbsent(canonical) { ReentrantLock(true) }
        if (local.isHeldByCurrentThread) return null
        local.lockInterruptibly()
        return try {
            FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                val lock = try {
                    channel.lock()
                } catch (failure: OverlappingFileLockException) {
                    // An independent, untracked owner inside this JVM could be the caller itself.
                    HandledFailures.record("upgrade_lock.overlapping_lock", failure)
                    null
                }
                lock?.use { run() }
            }
        } finally {
            local.unlock()
        }
    }
}
