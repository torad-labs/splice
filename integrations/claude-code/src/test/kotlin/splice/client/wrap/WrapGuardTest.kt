// NEW: V4-445 — the daemon's half of "stays wrapped across updates": WrapGuard reconciles once at start and when
// the bin directory changes. Real filesystem events on a real temp directory, no fake watch: the property under
// test is that the updater's rename is SEEN and answered, so each test waits for the result it names, not for a
// clock.
package splice.client.wrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WrapGuardTest {

    private val lines = CopyOnWriteArrayList<String>()
    private val rewrapped = CountDownLatch(1)

    private fun guard(rig: WrapRig): WrapGuard = WrapGuard(
        head = rig.head,
        binDir = rig.bin,
        log = { line ->
            lines += line
            if ("claude now launches" in line) rewrapped.countDown()
        },
        tickSeconds = TICK_SECONDS,
    )

    @Test
    fun `an update that lands while the guard watches is wrapped again, by the event and not the tick`(
        @TempDir home: Path,
    ) {
        val rig = WrapRig(home).also { it.linkCmdToReal() }
        assertTrue(rig.head.wrap() is WrapResult.Ok)
        guard(rig).use { guard ->
            guard.start()
            // The start-up reconcile races the first update and may serve it, so the first update only proves the
            // guard is past its start. Only the directory event can serve the second within the wait: the tick is
            // 30 s. Each wait is for the result, not the log line, which a reconcile that sees the new version
            // beside the recorded one before the updater's rename also writes.
            rig.update("2.1.291")
            assertTrue(waitFor { wrapped(rig) }, "not wrapped after the first update: $lines")
            val next = rig.update("2.1.292")
            assertTrue(waitFor { wrapped(rig) }, "not wrapped again: $lines")
            assertEquals(next.toRealPath().toString(), rig.head.realBinaryPath())
        }
    }

    @Test
    fun `an update that landed while the daemon was down is wrapped again at start`(@TempDir home: Path) {
        val rig = WrapRig(home).also { it.linkCmdToReal() }
        assertTrue(rig.head.wrap() is WrapResult.Ok)
        val next = rig.update("2.1.293")

        guard(rig).use { guard ->
            guard.start()
            assertTrue(rewrapped.await(EVENT_WAIT_SECONDS, TimeUnit.SECONDS), "not wrapped again: $lines")
            assertEquals(next.toRealPath().toString(), rig.head.realBinaryPath())
        }
    }

    @Test
    fun `an unwrapped home is left alone and says nothing`(@TempDir home: Path) {
        val rig = WrapRig(home).also { it.linkCmdToReal() }
        guard(rig).use { guard ->
            guard.start()
            rig.update("2.1.294")
            assertTrue(!rewrapped.await(SETTLE_SECONDS, TimeUnit.SECONDS), "wrapped a home that never was: $lines")
            assertEquals(rig.versions.resolve("2.1.294"), rig.cmd.toRealPath())
        }
        assertEquals(emptyList<String>(), lines)
    }

    @Test
    fun `a bin directory that does not exist yet is retried on the tick, never fatal`(@TempDir home: Path) {
        val rig = WrapRig(home).also { it.linkCmdToReal() }
        assertTrue(rig.head.wrap() is WrapResult.Ok)
        val missing = home.resolve("no-bin-yet")
        val guard = WrapGuard(rig.head, missing, { lines += it }, tickSeconds = 1)
        guard.use {
            it.start()
            val refusals = { lines.count { line -> "cannot watch $missing" in line } }
            assertTrue(waitFor { refusals() >= 2 }, "the watch is tried again on the tick: $lines")

            Files.createDirectories(missing)
            // a tick already under way may still find it missing; every later one watches it
            val before = refusals()
            CountDownLatch(1).await(TICKS_AFTER, TimeUnit.SECONDS)
            assertTrue(refusals() <= before + 1, "the folder that appeared is watched: $lines")
            rig.update("2.1.295")
            assertTrue(waitFor { wrapped(rig) }, "the guard still runs: $lines")
        }
    }

    /** Every stop and hand-over closes the guard, and each one used to log its own close as a failure. */
    @Test
    fun `closing a watching guard reports no failure`(@TempDir home: Path) {
        val rig = WrapRig(home).also { it.linkCmdToReal() }
        for (binDir in listOf(rig.bin, home.resolve("no-bin-yet"))) {
            val before = guardFailures()
            val running = guardThreads()
            val guard = WrapGuard(rig.head, binDir, { lines += it }, TICK_SECONDS)
            guard.start()
            assertTrue(waitFor { (guardThreads() - running).any { it.state == Thread.State.TIMED_WAITING } })

            guard.close()

            assertTrue(waitFor { (guardThreads() - running).isEmpty() }, "the guard is still running")
            assertEquals(before, guardFailures(), "closing the guard on $binDir reported a failure")
        }
    }

    private fun guardThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filter { it.name == "wrap-guard" }.toSet()

    private fun guardFailures(): Int = HandledFailures.recent().count { it.operation.startsWith("wrap_guard.") }

    private fun wrapped(rig: WrapRig): Boolean = rig.cmd.toRealPath() == rig.shim.toRealPath()

    private fun waitFor(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(EVENT_WAIT_SECONDS)
        val latch = CountDownLatch(1)
        while (System.nanoTime() < deadline && !condition()) latch.await(POLL_MS, TimeUnit.MILLISECONDS)
        return condition()
    }
}

private const val TICK_SECONDS = 30L
private const val EVENT_WAIT_SECONDS = 10L
private const val SETTLE_SECONDS = 2L
private const val TICKS_AFTER = 4L
private const val POLL_MS = 50L
