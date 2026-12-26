package splice.server.load

import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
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

/** A turn owns one empty file until it ends. If unlink fails, writing one byte releases it for every worker.
 *  Only admissions serialize; a release concurrent with a count can only make its verdict conservative. */
internal class SharedInflightSlots(folder: Path) {
    private val directory = folder.toAbsolutePath().normalize().resolve("inflight-slots")
    private val owner = ProcessHandle.current()
    private val started = birth(owner)
    private val failedReleases = ConcurrentHashMap.newKeySet<Path>()
    private val prepared by lazy {
        SecureFile.ownerOnlyDirectory(directory)?.let { throw IOException(it) }
        directory.resolve(ADMISSION_LOCK)
    }

    /** An uncapped worker still publishes its turns: the successor may start with a cap. */
    fun tryAcquire(limit: Int): SharedSlotAcquire = try {
        admissionIo.withLock {
            val result = open(prepared).use { channel -> channel.lock().use { acquire(limit) } }
            if (result is SharedSlotAcquire.Admitted) {
                val _ = activeLeases.add(result.lease)
            }
            result
        }
    } catch (failure: DirectoryIteratorException) {
        unavailable(failure)
    } catch (failure: IOException) {
        unavailable(failure)
    }

    fun release(lease: Path) {
        val _ = activeLeases.remove(lease)
        val settled = sweep(lease) || markReleased(lease)
        val _ = if (settled) failedReleases.remove(lease) else failedReleases.add(lease)
    }

    /** Retry unpublished releases at admission and when the listener stops, while this PID is still alive. */
    fun retryReleases() {
        failedReleases.forEach(::release)
    }

    private fun sweep(lease: Path): Boolean = try {
        val _ = Files.deleteIfExists(lease)
        true
    } catch (failure: IOException) {
        HandledFailures.record("server_load.shared_slots_release", failure)
        false
    }

    private fun markReleased(lease: Path): Boolean = try {
        // No CREATE: a concurrent sweep must not resurrect the lease.
        Files.newOutputStream(lease, WRITE, NOFOLLOW_LINKS).use { it.write(1) }
        true
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("server_load.shared_slot_already_gone", failure)
        true
    } catch (failure: IOException) {
        HandledFailures.record("server_load.shared_slot_mark_release", failure)
        false
    }

    private fun unavailable(failure: Exception): SharedSlotAcquire {
        HandledFailures.record("server_load.shared_slots_acquire", failure)
        return SharedSlotAcquire.Unavailable
    }

    private fun acquire(limit: Int): SharedSlotAcquire {
        retryReleases()
        if (failedReleases.isNotEmpty()) return SharedSlotAcquire.Unavailable
        val held = Files.newDirectoryStream(directory, "*.slot").use { entries -> entries.count(::keep) }
        if (limit > 0 && held >= limit) return SharedSlotAcquire.Full(held)
        val lease = directory.resolve("${owner.pid()}_${started ?: UNKNOWN_BIRTH}_${UUID.randomUUID()}.slot")
        val mode = SecureFile.CREATE_0600
        val created = if (mode == null) Files.createFile(lease) else Files.createFile(lease, mode)
        return SharedSlotAcquire.Admitted(created)
    }

    private fun keep(lease: Path): Boolean {
        val marked = try {
            Files.size(lease) > 0L && Files.isRegularFile(lease, NOFOLLOW_LINKS)
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("server_load.shared_slot_already_gone", failure)
            return false
        }
        if (!marked && ownerIsLive(lease)) return true
        val _ = sweep(lease)
        return false
    }

    private fun ownerIsLive(lease: Path): Boolean {
        val name = lease.fileName.toString()
        val pid = name.substringBefore('_').toLongOrNull()?.takeIf { it > 0 } ?: return true
        if (pid == owner.pid()) return lease in activeLeases
        val expected = name.substringAfter('_').substringBefore('_').toLongOrNull()
        val process = ProcessHandle.of(pid).orElse(null)
        return process != null && process.isAlive && sameBirth(expected, birth(process))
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

// A live PID alone does not identify a live lease after a listener restarts inside this JVM.
private val activeLeases = ConcurrentHashMap.newKeySet<Path>()

private val lockOptions = setOf<OpenOption>(CREATE, WRITE, NOFOLLOW_LINKS)
private const val ADMISSION_LOCK = "admission.lock"

// why: an unavailable process birth is not evidence that a PID was reused; keep its lease until the PID exits.
private const val UNKNOWN_BIRTH = -1L
