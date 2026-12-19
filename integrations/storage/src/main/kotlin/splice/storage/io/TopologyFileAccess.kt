package splice.storage.io

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

// why: a save holds the lock across one re-read, one compare and one rename, well under a second. A holder
// past five seconds is wedged, and the save fails rather than parking a console request or a CLI behind it.
private const val TOPOLOGY_LOCK_WAIT_MS = 5_000L

// why: ten milliseconds between tries keeps a contended save prompt without spinning a core.
private const val TOPOLOGY_LOCK_POLL_MS = 10L

/** V4-279: where a rewrite of splice.toml lands, for both of its writers (this one and `splice add`'s):
 *  the file itself, or the target of the link the operator configured, so the link stays theirs.
 *  SecureFile does not follow links, by design: it also writes credentials, where a planted link must
 *  never redirect a secret; a config the operator linked on purpose is resolved here instead. */
public object TopologyFileTarget {
    public fun of(configured: Path): Path =
        if (Files.isSymbolicLink(configured)) configured.toRealPath() else configured
}

/** One cross-process lock over every save's re-read, compare and rename. Two saves
 *  that read the same bytes both passed the staleness check, and the later rename discarded the earlier edit
 *  while both reported success. The lock is an empty `.<name>.lock` beside the file's real target, the one place
 *  every writer of that file agrees on whatever folder it started from. It is never removed, so a waiting
 *  process locks the same inode as the holder, and a holder past [TOPOLOGY_LOCK_WAIT_MS] fails the save.
 *
 *  Round 6: this process's saves also take [inProcess] around the lock file's whole channel, from open to close,
 *  as KeyStore's writes do. A POSIX record lock belongs to the process, and closing any descriptor of the file
 *  drops it: a save closing its channel after another save here had locked through its own would have let a
 *  third process in mid-rename. */
public object TopologyFileLock {
    @PublishedApi
    internal val inProcess: ReentrantLock = ReentrantLock()

    public inline fun <T> held(configured: Path, write: () -> T): T {
        enter(configured)
        try {
            return open(configured).use { channel -> acquire(channel, configured).use { write() } }
        } finally {
            inProcess.unlock()
        }
    }

    @PublishedApi
    internal fun enter(configured: Path) {
        if (!inProcess.tryLock(TOPOLOGY_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            throw FileSystemException("$configured", null, "another save of this file in this process is still running")
        }
    }

    @PublishedApi
    internal fun open(configured: Path): FileChannel {
        // A link that no longer resolves still gets a lock, beside the path the operator gave, so the save
        // goes on to the re-read that refuses it instead of failing here first.
        val target = Cancellables.runCatchingCancellable { TopologyFileTarget.of(configured) }
            .fold(
                onSuccess = { it },
                onFailure = { failure ->
                    HandledFailures.record("topology_writer.resolve_lock_target", failure)
                    configured
                },
            )
            .toAbsolutePath()
        val lock = target.resolveSibling(".${target.fileName}.lock")
        return FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    }

    /** Only another process can hold the file lock here: this one's saves already wait on [inProcess]. */
    @PublishedApi
    internal fun acquire(channel: FileChannel, configured: Path): FileLock {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TOPOLOGY_LOCK_WAIT_MS)
        while (true) {
            channel.tryLock()?.let { return it }
            if (System.nanoTime() >= deadline) {
                throw FileSystemException("$configured", null, "another save of this file is still running")
            }
            Thread.sleep(TOPOLOGY_LOCK_POLL_MS)
        }
    }
}
