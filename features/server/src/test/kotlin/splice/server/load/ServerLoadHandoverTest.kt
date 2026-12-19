// Regression tests for cross-worker server-wide concurrency accounting during upgrade handover:
// two ServerLoad instances sharing a state folder must never exceed inflight_total combined, and stale or
// reused PIDs left by crashed workers are reaped automatically.
package splice.server.load

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerLimits
import splice.core.wire.HttpStatus
import splice.server.profile.LimitVerdict
import splice.server.relay.HeadUpstreams
import splice.server.relay.UpstreamApi
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

internal class ServerLoadHandoverTest {
    @TempDir
    lateinit var folder: Path

    private val upstreams = UpstreamApi(object : HeadUpstreams {})

    @Test
    fun `predecessor and successor combined never exceed inflight_total across handover`() {
        val limits = ServerLimits(inflightTotal = 2)
        val predecessor = ServerLoad(limits, upstreams, folder)
        val successor = ServerLoad(limits, upstreams, folder)

        val p1 = admit(predecessor)
        val p2 = admit(predecessor)

        val refusedBySuccessor = assertInstanceOf(LimitVerdict.Refused::class.java, successor.begin())
        assertTrue("inflight_total = 2" in refusedBySuccessor.why, refusedBySuccessor.why)
        assertTrue("2 turns in flight" in refusedBySuccessor.why, refusedBySuccessor.why)

        // Predecessor finishes one turn: successor may now take exactly one place (1 + 1 == 2).
        p1.giveBack()
        val s1 = admit(successor)
        val refusedAgain = assertInstanceOf(LimitVerdict.Refused::class.java, successor.begin())
        assertTrue("inflight_total = 2" in refusedAgain.why, refusedAgain.why)

        // Predecessor finishes/closes: its remaining slot is freed and successor can fill up to 2.
        p2.giveBack()
        val s2 = admit(successor)
        assertInstanceOf(LimitVerdict.Refused::class.java, successor.begin())

        s1.giveBack()
        s2.giveBack()
        assertEquals(0, successor.inflight())
    }

    @Test
    fun `dead processes and reused PIDs do not occupy capacity`() {
        val dir = Files.createDirectory(folder.resolve("inflight-slots"))
        Files.createFile(dir.resolve("999999999_1000_dead.slot"))
        Files.createFile(dir.resolve("${ProcessHandle.current().pid()}_1_reused.slot"))

        val load = ServerLoad(ServerLimits(inflightTotal = 1), upstreams, folder)
        val admitted = admit(load)
        val refused = assertInstanceOf(LimitVerdict.Refused::class.java, load.begin())
        assertTrue("inflight_total = 1" in refused.why, refused.why)

        admitted.giveBack()
        val next = admit(load)
        next.giveBack()
    }

    @Test
    fun `the owner retries when a release can neither be unlinked nor marked`() {
        val limits = ServerLimits(inflightTotal = 1)
        val predecessor = ServerLoad(limits, upstreams, folder)
        val place = admit(predecessor)
        val lease = Files.newDirectoryStream(folder.resolve("inflight-slots"), "*.slot").use { it.single() }
        Files.delete(lease)
        Files.createDirectory(lease)
        val obstruction = Files.createFile(lease.resolve("obstruction"))

        place.giveBack()
        val refused = assertInstanceOf(LimitVerdict.Refused::class.java, predecessor.begin())
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refused.status)
        Files.delete(obstruction)

        admit(predecessor).giveBack()
    }

    @Test
    fun `an independent successor ignores a release marked while unlink was unavailable`() {
        assumeTrue(Files.getFileStore(folder).supportsFileAttributeView("posix"))
        val owner = SharedInflightSlots(folder)
        val successor = SharedInflightSlots(folder)
        val lease = assertInstanceOf(SharedSlotAcquire.Admitted::class.java, owner.tryAcquire(1)).lease
        try {
            withUnlinkBlocked(lease.parent) { owner.release(lease) }

            // Another process cannot see our JVM's registry and needs proof of release on disk.
            assertTrue(Files.size(lease) > 0L, "release must be recoverable without this JVM's registry")
            val accepted = assertInstanceOf(SharedSlotAcquire.Admitted::class.java, successor.tryAcquire(1))
            successor.release(accepted.lease)
            assertTrue(Files.notExists(lease), "the successor left the retired lease behind")
        } finally {
            owner.release(lease)
        }
    }

    @Test
    fun `a replacement listener reclaims a same-process lease that could not be released during shutdown`() {
        assumeTrue(Files.getFileStore(folder).supportsFileAttributeView("posix"))
        val limits = ServerLimits(inflightTotal = 1)
        val owner = ServerLoad(limits, upstreams, folder)
        val place = admit(owner)
        val directory = folder.resolve("inflight-slots")
        val lease = Files.newDirectoryStream(directory, "*.slot").use { it.single() }

        val permit = Files.getPosixFilePermissions(lease)
        try {
            Files.setPosixFilePermissions(lease, permit - PosixFilePermission.OWNER_WRITE)
            assumeFalse(Files.isWritable(lease), "this account can mark a read-only lease")
            withUnlinkBlocked(directory) {
                owner.retire()
                place.giveBack()
                owner.retryReleasedPlaces()
                assertEquals(0L, Files.size(lease), "the retiring listener must be unable to publish the release")
            }
        } finally {
            Files.setPosixFilePermissions(lease, permit)
        }

        val successor = ServerLoad(limits, upstreams, folder)
        val accepted = admit(successor)
        try {
            assertTrue(Files.notExists(lease), "the replacement listener did not sweep the stranded lease")
            assertInstanceOf(LimitVerdict.Refused::class.java, successor.begin())
        } finally {
            accepted.giveBack()
        }
    }

    private fun withUnlinkBlocked(directory: Path, work: () -> Unit) {
        val permit = Files.getPosixFilePermissions(directory)
        try {
            Files.setPosixFilePermissions(directory, permit - PosixFilePermission.OWNER_WRITE)
            assumeFalse(Files.isWritable(directory), "this account can unlink even without write permission")
            work()
        } finally {
            Files.setPosixFilePermissions(directory, permit)
        }
    }

    private fun admit(load: ServerLoad): ServerLoad.Place = when (val verdict = load.begin()) {
        is LimitVerdict.Admitted -> verdict.place
        is LimitVerdict.Refused -> error(verdict.why)
    }
}
