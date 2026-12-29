package splice.app.instrumentation

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfHistoryRead
import splice.observability.runtime.PerfWorkPhase
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import splice.usage.observability.PerfTelemetry
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

// why: how long a loaded machine may take to reach the recorder's first checkpoint; the poll ends as soon as it has.
private const val QUEUED_WAIT_MS = 20_000L

// why: the pause between two looks at whether the checkpoint is queued.
private const val QUEUED_POLL_MS = 20L

// why: how long the saved records may wait for the JVM's shared work budget to have room for reading them.
private const val HISTORY_WAIT_MS = 20_000L

// why: the pause between two reads while the budget is busy; other work gives its room back within milliseconds.
private const val HISTORY_POLL_MS = 50L

// why: the write frees itself after this, well past the queue's wait and the 4 s a hand-over may take, so a hand-over
// that waits for the disk fails the test instead of hanging it.
private const val STUCK_AT_MOST_S = 60L

class PerfHandoverCloseTest {
    @Test
    fun `a stuck disk neither delays nor fails a hand-over, and what was already queued is saved after it`(
        @TempDir directory: Path,
    ) {
        val stuck = CountDownLatch(1)
        val writing = CountDownLatch(1)
        val retiring = TestPerfTelemetry.over(directory)
        val tookMs = try {
            assertTrue(
                AsyncFileIo.submit {
                    writing.countDown()
                    val _ = stuck.await(STUCK_AT_MOST_S, TimeUnit.SECONDS)
                },
            )
            assertTrue(writing.await(QUEUED_WAIT_MS, TimeUnit.MILLISECONDS), "the stuck write never began")
            retiring.start()
            awaitQueuedCheckpoint()
            val began = System.nanoTime()
            runBlocking { retiring.close(settleMs = 200) }
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        } finally {
            stuck.countDown()
        }
        assertTrue(tookMs < 4_000, "the hand-over waited $tookMs ms for the disk")

        val saved = StatePaths(baseOverride = directory).perfAggregatesDir.resolve("checkpoint.json")
        assertTrue(AsyncFileIo.awaitFile(saved), "the queued records were lost")
        val next = TestPerfTelemetry.over(directory)
        next.start()
        try {
            val kept = history(next)
            try {
                val before = kept.snapshots.filter { it.identity.bootId == retiring.identity.bootId }
                assertTrue(before.any { it.points.isNotEmpty() }, "the retiring daemon's records: ${kept.coverage}")
            } finally {
                PerfWorkBudget.release(kept)
            }
        } finally {
            runBlocking { next.close() }
        }
    }

    /** The recorder's first periodic checkpoint is queued behind the stuck write once nobody else can start one. */
    private fun awaitQueuedCheckpoint() {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(QUEUED_WAIT_MS)
        while (true) {
            val free = PerfWorkPhase.tryCheckpoint() ?: return
            free.close()
            assertTrue(System.nanoTime() < deadline, "the recorder never queued a checkpoint")
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(QUEUED_POLL_MS))
        }
    }

    /** The saved records, read again while the shared budget is busy, as any caller does with a `memory_busy` answer. The
     *  checkpoint of the daemon that was just closed, and other tests in this JVM, may still hold their room. */
    private fun history(telemetry: PerfTelemetry): PerfHistoryRead {
        val files = checkNotNull(telemetry.sources.history())
        val now = System.currentTimeMillis()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HISTORY_WAIT_MS)
        var read = files.read(now - 120_000L, now + 60_000L)
        while (read.coverage.issues.any { it.code == "memory_busy" } && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(HISTORY_POLL_MS))
            read = files.read(now - 120_000L, now + 60_000L)
        }
        return read
    }
}
