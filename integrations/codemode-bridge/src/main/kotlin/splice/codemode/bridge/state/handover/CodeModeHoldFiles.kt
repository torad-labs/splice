// NEW: #525 (2026-11-12): the file a retiring daemon holds beside each code-mode conversation it still answers.
package splice.codemode.bridge.state.handover

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** #525: a code-mode conversation belongs to one daemon at a time. A daemon that retires with a turn of a
 *  conversation still running keeps an OS lock on `<name>.held` beside that conversation's journal until it has
 *  written the conversation for the last time; the next daemon leaves the journal alone while the lock is held. The
 *  OS drops the lock when the process ends, so a daemon that dies leaves only a stale file, which the next one
 *  deletes. The name has no `.jsonl`, so the directory's journal and lock patterns never match it. */
internal object CodeModeHoldFiles {
    const val HELD_SUFFIX: String = ".held"

    /** The conversation name a hold, journal or lock file carries: the hash before the first dot. */
    fun name(file: Path): String = file.fileName.toString().substringBefore('.')

    /** The hold file beside [journal]. */
    fun beside(journal: Path): Path = journal.resolveSibling(name(journal) + HELD_SUFFIX)

    /** An exclusive lock on [hold], created if missing; null when it cannot be taken. A holder letting go removes the
     *  file it locks, so a lock on a file [hold] no longer names holds nothing and is taken again. */
    fun take(hold: Path): FileLock? {
        while (true) {
            // Taking a hold nobody had made only makes its file; the next pass locks it under the name it has.
            val named = if (Files.exists(hold)) identity(hold) else null
            val lock = lock(hold)
            if (named != null && identity(hold) == named) return lock
            lock?.channel()?.close()
        }
    }

    /** Which file [hold] names now, or null when it names none. A stat alone: closing a second channel on the file
     *  would drop this process's lock on it. */
    private fun identity(hold: Path): Any? = try {
        Files.getAttribute(hold, "fileKey")
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("codex.hold_files.identity_vanished", failure)
        null
    }

    private fun lock(hold: Path): FileLock? {
        val channel = FileChannel.open(hold, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val lock = try {
            channel.tryLock()
        } catch (failure: OverlappingFileLockException) {
            HandledFailures.record("codex.hold_files.take_overlap", failure)
            null
        } catch (failure: IOException) {
            channel.close()
            throw failure
        }
        if (lock == null) channel.close()
        return lock
    }

    /** Removes the file [lock] holds, then lets the lock go, so nobody can lock a file about to be removed. */
    fun release(lock: FileLock, hold: Path) {
        lock.channel().use { Files.deleteIfExists(hold) }
    }

    /** True while another daemon, or another holder in this one, keeps the lock on [hold]. A missing file is free.
     *  The probe takes a shared lock on a read-only channel, which an exclusive holder refuses. */
    fun heldElsewhere(hold: Path): Boolean {
        if (Files.notExists(hold)) return false
        return try {
            FileChannel.open(hold, StandardOpenOption.READ).use { channel ->
                val probe = channel.tryLock(0L, Long.MAX_VALUE, true)
                probe?.release()
                probe == null
            }
        } catch (failure: OverlappingFileLockException) {
            HandledFailures.record("codex.hold_files.probe_overlap", failure)
            true
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("codex.hold_files.probe_vanished", failure)
            false
        }
    }
}
