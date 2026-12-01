package splice.server.load

import splice.core.util.HandledFailures
import splice.core.util.SecureFile
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal sealed class SharedSlotAcquire {
    data class Admitted(val lease: Path) : SharedSlotAcquire()

    data class Full(val held: Int) : SharedSlotAcquire()

    data object Unavailable : SharedSlotAcquire()
}

/** A turn owns one empty file until it ends. Only admissions serialize: removals concurrent with a count can only
 *  make its verdict conservative. Atomic file creation means a dying writer cannot damage another worker's lease. */
internal class SharedInflightSlots(folder: Path) {
    private val directory = folder.toAbsolutePath().normalize().resolve("inflight-slots")
    private val owner = ProcessHandle.current()
    private val started = birth(owner)
    private val prepared by lazy {
        SecureFile.ownerOnlyDirectory(directory)?.let { throw IOException(it) }
        directory.resolve(ADMISSION_LOCK)
    }

    /** An uncapped worker still publishes its turns: the successor may start with a cap. */
    fun tryAcquire(limit: Int): SharedSlotAcquire = try {
        admissionIo.withLock {
            open(prepared).use { channel -> channel.lock().use { acquire(limit) } }
        }
    } catch (failure: DirectoryIteratorException) {
        unavailable(failure)
    } catch (failure: IOException) {
        unavailable(failure)
    }

    fun release(lease: Path) {
        try {
            val _ = Files.deleteIfExists(lease)
        } catch (failure: IOException) {
            val _ = failedReleases.add(lease)
            HandledFailures.record("server_load.shared_slots_release", failure)
        }
    }

    /** Retry before counting leases. If cleanup is still impossible, refuse rather than accumulate abandoned files. */
    private fun retryReleases() {
        failedReleases.filter { it.parent == directory }.forEach(::retryRelease)
    }

    private fun retryRelease(lease: Path) {
        val _ = Files.deleteIfExists(lease)
        val _ = failedReleases.remove(lease)
    }

    private fun unavailable(failure: Exception): SharedSlotAcquire {
        HandledFailures.record("server_load.shared_slots_acquire", failure)
        return SharedSlotAcquire.Unavailable
    }

    private fun acquire(limit: Int): SharedSlotAcquire {
        retryReleases()
        val held = Files.newDirectoryStream(directory, "*.slot").use { entries -> entries.count(::keep) }
        if (limit > 0 && held >= limit) return SharedSlotAcquire.Full(held)
        val lease = directory.resolve("${owner.pid()}_${started ?: UNKNOWN_BIRTH}_${UUID.randomUUID()}.slot")
        val mode = SecureFile.CREATE_0600
        val created = if (mode == null) Files.createFile(lease) else Files.createFile(lease, mode)
        return SharedSlotAcquire.Admitted(created)
    }

    private fun keep(lease: Path): Boolean {
        val name = lease.fileName.toString()
        val pid = name.substringBefore('_').toLongOrNull()?.takeIf { it > 0 } ?: return true
        val expected = name.substringAfter('_').substringBefore('_').toLongOrNull()
        if (isLive(pid, expected)) return true
        val _ = Files.deleteIfExists(lease)
        return false
    }

    private fun isLive(pid: Long, expected: Long?): Boolean {
        if (pid == owner.pid()) return sameBirth(expected, started)
        val process = ProcessHandle.of(pid).orElse(null) ?: return false
        return process.isAlive && sameBirth(expected, birth(process))
    }

    private fun sameBirth(expected: Long?, actual: Long?): Boolean =
        expected == null || expected == UNKNOWN_BIRTH || actual == null || expected == actual

    private fun birth(process: ProcessHandle): Long? =
        process.info().startInstant().map(Instant::toEpochMilli).orElse(null)

    private fun open(file: Path): FileChannel {
        val mode = SecureFile.CREATE_0600
        return if (mode == null) FileChannel.open(file, lockOptions) else FileChannel.open(file, lockOptions, mode)
    }
}

// The kernel lock excludes other processes; this lock serializes file-lock acquisitions within this JVM.
private val admissionIo = ReentrantLock()

// A successor in the same JVM must also be able to recover a retiring listener's failed releases.
private val failedReleases = ConcurrentHashMap.newKeySet<Path>()

private val lockOptions = setOf<OpenOption>(CREATE, WRITE, NOFOLLOW_LINKS)
private const val ADMISSION_LOCK = "admission.lock"

// why: an unavailable process birth is not evidence that a PID was reused; keep its lease until the PID exits.
private const val UNKNOWN_BIRTH = -1L
