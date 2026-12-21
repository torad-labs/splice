package splice.sessions.peerhost.owner

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.store.PeerOwnerProcesses
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

// why: matches the production 2s liveness poll interval under virtual test time.
private const val WATCH_POLL_MS = 2_000L

// why: long enough to prove multiple consecutive timeouts never cancel the underlying exit future.
private const val SURVIVAL_TICKS = 5

// why: proves mid-interval exit wakes immediately rather than waiting for the next poll boundary.
private const val MID_INTERVAL_MS = 250L

// why: much longer than REAL_EXIT_TIMEOUT_MS so a real child exit proves onExit() wakes immediately.
private const val LONG_POLL_MS = 60_000L

// why: bounds real process exit observation so a stalled watcher fails quickly instead of hanging.
private const val REAL_EXIT_TIMEOUT_MS = 5_000L

// why: bounds child cleanup reaping in fixture teardown.
private const val REAP_SECONDS = 5L

private class LiveOwnerProcess : AutoCloseable {
    val process: Process = ProcessBuilder("/bin/sh", "-c", "read _").start()
    val pid: Long get() = process.pid()
    val handle: ProcessHandle get() = process.toHandle()

    override fun close() {
        process.destroyForcibly()
        process.waitFor(REAP_SECONDS, TimeUnit.SECONDS)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PeerOwnerWatchTest {
    @Test
    fun `survives multiple poll intervals without cancelling exit and returns immediately on exit`() = runTest {
        LiveOwnerProcess().use { child ->
            val owner = checkNotNull(PeerOwnerProcesses().capture(child.pid))
            val exit = CompletableFuture<ProcessHandle>()
            val watch = PeerOwnerWatch(pollIntervalMs = WATCH_POLL_MS)

            val watching = launch { watch.awaitExit(owner, exit) }
            runCurrent()
            assertTrue(watching.isActive)

            repeat(SURVIVAL_TICKS) { tick ->
                advanceTimeBy(WATCH_POLL_MS)
                runCurrent()
                assertTrue(watching.isActive, "watcher stopped early on tick ${tick + 1} while owner is alive")
                assertFalse(exit.isCancelled, "poll timeout cancelled exit future on tick ${tick + 1}")
                assertFalse(exit.isDone, "exit future became done on tick ${tick + 1} while owner is alive")
            }

            advanceTimeBy(MID_INTERVAL_MS)
            runCurrent()
            val exitTime = currentTime
            assertTrue(watching.isActive)

            exit.complete(child.handle)
            runCurrent()

            assertTrue(watching.isCompleted, "watcher did not return after exit future completed")
            assertFalse(watching.isCancelled)
            assertEquals(exitTime, currentTime, "watcher waited past exit completion for another poll tick")
        }
    }

    @Test
    fun `cleans up cleanly when watching coroutine is cancelled without cancelling exit future`() = runTest {
        LiveOwnerProcess().use { child ->
            val owner = checkNotNull(PeerOwnerProcesses().capture(child.pid))
            val exit = CompletableFuture<ProcessHandle>()
            val watch = PeerOwnerWatch(pollIntervalMs = WATCH_POLL_MS)

            val watching = launch { watch.awaitExit(owner, exit) }
            runCurrent()

            repeat(SURVIVAL_TICKS) {
                advanceTimeBy(WATCH_POLL_MS)
                runCurrent()
                assertTrue(watching.isActive)
            }

            watching.cancelAndJoin()

            assertTrue(watching.isCancelled)
            assertFalse(exit.isCancelled, "cancelling watcher must not cancel the shared exit future")
            assertFalse(exit.isDone, "cancelling watcher must not complete the exit future")

            assertTrue(exit.complete(child.handle))
            assertTrue(exit.isDone)
            assertFalse(exit.isCancelled)
        }
    }

    @Test
    fun `detects zombie owner on poll tick even when exit future never fires`(@TempDir proc: Path) = runTest {
        LiveOwnerProcess().use { child ->
            val pidDir = Files.createDirectories(proc.resolve(child.pid.toString()))
            Files.createSymbolicLink(pidDir.resolve("exe"), Path.of("/usr/local/bin/claude"))
            val statFile = pidDir.resolve("stat")
            Files.writeString(statFile, "${child.pid} (claude) S 1 1 1 0 -1 4194304 0\n")

            val processes = PeerOwnerProcesses(proc = proc)
            val owner = checkNotNull(processes.capture(child.pid))
            val exit = CompletableFuture<ProcessHandle>()
            val watch = PeerOwnerWatch(processes = processes, pollIntervalMs = WATCH_POLL_MS)

            val watching = launch { watch.awaitExit(owner, exit) }
            runCurrent()

            repeat(2) {
                advanceTimeBy(WATCH_POLL_MS)
                runCurrent()
                assertTrue(watching.isActive)
                assertFalse(exit.isCancelled)
                assertFalse(exit.isDone)
            }

            Files.writeString(statFile, "${child.pid} (claude) Z 1 1 1 0 -1 4194304 0\n")
            advanceTimeBy(WATCH_POLL_MS)
            runCurrent()

            assertTrue(watching.isCompleted, "watcher did not exit after owner became zombie")
            assertFalse(watching.isCancelled)
            assertFalse(exit.isCancelled)
            assertFalse(exit.isDone)
        }
    }

    @Test
    fun `real ProcessHandle await survives multiple poll ticks while alive and cancels cleanly`() = runTest {
        LiveOwnerProcess().use { child ->
            val owner = checkNotNull(PeerOwnerProcesses().capture(child.pid))
            val watch = PeerOwnerWatch(pollIntervalMs = WATCH_POLL_MS)

            val watching = launch { watch.await(owner) }
            runCurrent()

            repeat(SURVIVAL_TICKS) { tick ->
                advanceTimeBy(WATCH_POLL_MS)
                runCurrent()
                assertTrue(watching.isActive, "real ProcessHandle await exited early on tick ${tick + 1}")
            }

            watching.cancelAndJoin()
            assertTrue(watching.isCancelled)
        }
    }

    @Test
    fun `failed exit notification leaves a live owner watched until a poll finds it gone`() = runTest {
        LiveOwnerProcess().use { child ->
            val owner = checkNotNull(PeerOwnerProcesses().capture(child.pid))
            val exit = CompletableFuture<ProcessHandle>()
            val watch = PeerOwnerWatch(pollIntervalMs = WATCH_POLL_MS)
            val watching = launch(start = CoroutineStart.UNDISPATCHED) { watch.awaitExit(owner, exit) }

            exit.completeExceptionally(IllegalStateException("exit notification unavailable"))
            advanceTimeBy(WATCH_POLL_MS)
            runCurrent()
            assertTrue(watching.isActive, "notification failure is not evidence of owner exit")

            child.process.outputStream.close()
            assertTrue(child.process.waitFor(REAP_SECONDS, TimeUnit.SECONDS))
            advanceTimeBy(WATCH_POLL_MS)
            runCurrent()
            assertTrue(watching.isCompleted)
            assertFalse(watching.isCancelled)
        }
    }

    @Test
    fun `real ProcessHandle await returns promptly when the owner process exits`() = runBlocking {
        LiveOwnerProcess().use { child ->
            val owner = checkNotNull(PeerOwnerProcesses().capture(child.pid))
            val watch = PeerOwnerWatch(pollIntervalMs = LONG_POLL_MS)

            val watching = launch(start = CoroutineStart.UNDISPATCHED) { watch.await(owner) }
            assertTrue(watching.isActive, "the watcher must be waiting before the child exits")
            child.process.destroyForcibly()
            assertTrue(child.process.waitFor(REAP_SECONDS, TimeUnit.SECONDS))

            withTimeout(REAL_EXIT_TIMEOUT_MS) { watching.join() }
            assertTrue(watching.isCompleted)
            assertFalse(watching.isCancelled)
        }
    }
}
