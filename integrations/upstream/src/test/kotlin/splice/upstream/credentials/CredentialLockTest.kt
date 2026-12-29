// NEW (G1): CredentialLock pins — round-trip + release, same-JVM serialization (the intra-process
// Mutex half: a pure FileLock would throw OverlappingFileLockException on a same-JVM overlap rather
// than queue), and the "never lock the credential file itself" contract (the lock is a SIBLING file).
package splice.upstream.credentials

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.upstream.PollRuntime
import splice.upstream.Waiter
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class CredentialLockTest {
    /** auth.json in [dir], and a peer's hold on its sibling lock through a channel of its own, until [close]. */
    private class HeldByPeer(dir: Path) : AutoCloseable {
        val path: Path = Files.writeString(dir.resolve("auth.json"), "{}")
        private val holder = FileChannel.open(
            dir.resolve("auth.json.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
        )

        init {
            holder.lock()
        }

        /** Closing the channel releases its lock. */
        override fun close() {
            holder.close()
        }
    }

    @Test
    fun `withLock never touches the credential file - it locks a sibling lock file`(@TempDir tempDir: Path) = runTest {
        val path = tempDir.resolve("auth.json")
        Files.writeString(path, """{"token":"secret"}""")
        val lockPath = path.resolveSibling("auth.json.lock")
        assertFalse(Files.exists(lockPath)) // not created until first use

        CredentialLock.withLock(path) { /* no-op */ }

        assertEquals("""{"token":"secret"}""", Files.readString(path)) // credential untouched
        assertTrue(Files.exists(lockPath)) // sibling lock file created beside it
    }

    @Test
    fun `a peer holding the lock past the budget degrades to unlocked`(@TempDir dir: Path) = runBlocking {
        // The live-slow-peer case: a second channel holds the sibling .lock for LONGER than the
        // budget. withLock must return within budget+slack, log the honest degrade line, and the
        // block must still have run (bounded-and-unlocked beats hung; G1's layers own the race).
        HeldByPeer(dir).use { peer ->
            val logs = mutableListOf<String>()
            val asked = mutableListOf<Long>()
            val process = PollRuntime()
            val recorded = Waiter { ms ->
                asked += ms
                process.waiter.wait(ms)
            }
            var ran = false
            val t0 = System.currentTimeMillis()
            val result = CredentialLock.withLock(
                peer.path,
                waitMs = 600,
                log = logs::add,
                runtime = process.copy(waiter = recorded),
            ) {
                ran = true
                "went-unlocked"
            }
            val took = System.currentTimeMillis() - t0
            assertEquals("went-unlocked", result)
            assertTrue(ran, "the refresh block must still run after the degrade")
            assertTrue(took in 600..5_000, "must return within budget+slack, took ${took}ms")
            assertTrue(asked.sum() <= 600, "the polls never ask for more than the budget: $asked")
            assertTrue(
                logs.any { it.contains("proceeding unlocked") },
                "the degrade must be honestly logged, got $logs",
            )
        }
    }

    @Test
    fun `a peer releasing inside the budget hands the lock over normally`(@TempDir dir: Path) = runBlocking {
        val peer = HeldByPeer(dir)
        // The peer yields at the lock's FIRST backoff wait: that call is the proof withLock found the
        // lock held and entered its poll, so the hand-over is exercised on an event rather than on a
        // 300ms bet that the poll had started by then.
        var waits = 0
        val peerYieldsOnFirstWait = Waiter {
            if (waits++ == 0) peer.close()
        }
        val logs = mutableListOf<String>()
        val result = CredentialLock.withLock(
            peer.path,
            waitMs = 10_000,
            log = logs::add,
            runtime = PollRuntime(waiter = peerYieldsOnFirstWait),
        ) { "locked-run" }
        assertEquals("locked-run", result)
        assertEquals(1, waits, "the lock must have been contended exactly once before the hand-over")
        assertTrue(logs.none { it.contains("proceeding unlocked") }, "no degrade when the peer yields: $logs")
    }
}
