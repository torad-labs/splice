// NEW: AsyncFileIo contract — the pending-task cap (MAX_PENDING_TASKS = 2_048, private to the
// object) must reject submit() once saturated instead of growing the queue without bound. The
// single background worker is blocked on a latch so nothing drains mid-test, so the lane must end
// holding exactly MAX_PENDING_TASKS and reject the rest. The slots held when the test starts are
// READ (the lane's pending count), not assumed: the lane is process-wide, and a delayed task another test
// scheduled holds a slot until it runs. If the cap check were removed, the lane would end past the
// cap with nothing rejected, and both assertions below would fail.
package splice.storage.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AsyncFileIoTest {

    @Test
    fun `submit rejects once the pending cap is saturated, then drains clean`() = saturateThenDrain(heldByOthers = 0)

    @Test
    fun `a failed accepted append is not reported as a settled write`() {
        val file = Path.of("perf-append-failed.jsonl")
        assertTrue(AsyncFileIo.submitFor(file) { throw IllegalStateException("synthetic write failure") })
        assertTrue(!AsyncFileIo.awaitFile(file), "a failed append cannot certify read-your-writes")
        assertTrue(AsyncFileIo.submitFor(file) {})
        assertTrue(!AsyncFileIo.awaitFile(file), "a later append cannot erase the missing row")
        val settle = AsyncFileIo.settleFile(file)
        assertTrue(settle.settled, "nothing is pending once both appends ran, the lost one included")
        assertTrue(settle.lostAtMs != null, "the lost row is still reported, apart from pending writes")
        val clean = Path.of("perf-append-healthy.jsonl")
        assertTrue(AsyncFileIo.submitFor(clean) {})
        assertTrue(AsyncFileIo.awaitFile(clean), "a different path is unaffected")
        assertEquals(AsyncFileIo.FileSettle(settled = true, lostAtMs = null), AsyncFileIo.settleFile(clean))
    }

    @Test
    fun `pending writes under a root are its files and its owned tasks, delayed ones included, and no other`(
        @TempDir root: Path,
    ) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tracked = root.resolve("nested/perf.jsonl").toAbsolutePath().normalize()
        val sibling = root.resolveSibling("${root.fileName}-sibling").resolve("perf.jsonl")
        val owned = root.resolve("store").toAbsolutePath().normalize()
        val ownedRan = CountDownLatch(1)
        assertTrue(
            AsyncFileIo.submit {
                started.countDown()
                release.await()
            },
        )
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(AsyncFileIo.submitFor(tracked) {})
            assertTrue(AsyncFileIo.submitFor(sibling) {})
            assertTrue(AsyncFileIo.submit(delayMs = 50) {})
            assertTrue(AsyncFileIo.submit(delayMs = 50, owner = owned) { ownedRan.countDown() })
            assertTrue(AsyncFileIo.submit(owner = sibling.parent) {})
            val snapshot = AsyncFileIo.pendingUnder(root)
            assertEquals(2, snapshot.count, "the file write and the delayed owned task; other slots are not the root's")
            assertEquals(listOf(tracked, owned), snapshot.paths, "a sibling with the same name prefix is outside it")
        } finally {
            release.countDown()
        }
        assertTrue(AsyncFileIo.awaitFile(tracked))
        assertTrue(AsyncFileIo.awaitFile(sibling))
        assertTrue(AsyncFileIo.drain())
        assertTrue(ownedRan.await(5, TimeUnit.SECONDS), "the delayed owned task runs once its delay passes")
        assertTrue(AsyncFileIo.drain())
        assertEquals(AsyncFileIo.PendingWrites(0, emptyList()), AsyncFileIo.pendingUnder(root))
        val folder = tracked.parent
        assertTrue(AsyncFileIo.awaitDirectory(folder))
        assertTrue(AsyncFileIo.submitFor(tracked) { error("synthetic write failure") })
        assertTrue(AsyncFileIo.submitFor(tracked) {})
        assertTrue(!AsyncFileIo.awaitDirectory(folder), "a later write does not bring the lost one back")
        assertTrue(!AsyncFileIo.awaitDirectory(folder), "nor does having waited for it")
    }

    private fun saturateThenDrain(heldByOthers: Int, onDrained: (rejected: Int) -> Unit = {}) {
        val margin = 32 // submissions past the cap, to prove rejection isn't a one-off boundary fluke

        repeat(heldByOthers) {
            assertTrue(AsyncFileIo.submit(OTHER_CALLER_DELAY_MS) {}, "the other caller's task must be accepted")
        }
        val workerStarted = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)

        // Occupy the single worker thread so nothing drains while the pending count is saturated.
        assertTrue(
            AsyncFileIo.submit {
                workerStarted.countDown()
                releaseWorker.await()
            },
            "the blocking task itself must be accepted",
        )
        val accepted = AtomicInteger(0)
        val rejected = AtomicInteger(0)
        val ran = AtomicInteger(0)
        val ranPermits = Semaphore(0)
        try {
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS), "worker never picked up the blocking task")
            holdRepeatedFileWrites()
            // The lane is process-wide: the blocking task holds a slot, and so does any delayed task another
            // test in this JVM scheduled and the blocked worker cannot run yet. CI run 36387318177 counted
            // 2046 for an assumed 2047 on exactly that. So the slots already held are read, never assumed.
            val held = AsyncFileIo.workSnapshot.pending
            assertTrue(held >= 1 + heldByOthers, "the blocking task and the other caller's tasks hold slots ($held)")

            repeat(MAX_PENDING_TASKS + margin) {
                val ok = AsyncFileIo.submit {
                    ran.incrementAndGet()
                    ranPermits.release()
                }
                if (ok) accepted.incrementAndGet() else rejected.incrementAndGet()
            }

            // The cap is exact: the lane holds MAX_PENDING_TASKS, never one more and never one fewer. Only the
            // slots free when the loop began were ours to take; a task another thread submits mid-loop can take
            // one of them, which is why this bounds `accepted` from above instead of pinning it.
            val saturated = AsyncFileIo.workSnapshot.pending
            assertEquals(MAX_PENDING_TASKS, saturated, "expected the lane to saturate exactly at its cap")
            val free = MAX_PENDING_TASKS - held
            assertTrue(accepted.get() <= free, "accepted ${accepted.get()} past the $free free slots")
            assertEquals(MAX_PENDING_TASKS + margin, accepted.get() + rejected.get(), "all submissions counted")
            assertTrue(rejected.get() >= margin, "expected submit() to return false once the pending cap was saturated")
            assertRejectedFileRow()
        } finally {
            // A failed assertion above must not leave the process-wide lane blocked: every later test in
            // this JVM that writes through it would then fail for this test's reason, not its own.
            releaseWorker.countDown()
        }

        // Wait for every accepted task to actually run before calling drain(): drain() itself
        // calls submit() for its completion marker, and while the queue is still draining, pending
        // can transiently sit AT the cap (the just-finished blocking task's own decrement races the
        // marker's increment) — waiting for every run first removes that race instead of masking it.
        // Each task releases one permit, so acquiring `accepted` of them IS every accepted task having
        // run: an event with a deadline, not a poll of real time.
        assertTrue(
            ranPermits.tryAcquire(accepted.get(), 10, TimeUnit.SECONDS),
            "accepted tasks never all ran once the worker was released",
        )
        assertEquals(accepted.get(), ran.get(), "expected every accepted task to run once the worker was released")

        assertTrue(AsyncFileIo.drain(10_000), "drain timed out waiting for the queue to empty")
        assertAcceptedFileRow()
        onDrained(rejected.get())
    }

    /** The lane cannot report its own saturation through itself, so its worker writes the episode, on its own
     *  thread, before its next task. A refused write keeps the count, and the next task offers it again; once a
     *  write lands the count falls by what it reported, so nothing is said twice. */
    @Test
    fun `a drop episode is written by the lane's worker before its next task, kept until it lands, then said once`() {
        val reports = CopyOnWriteArrayList<DropEpisode>()
        val threads = CopyOnWriteArrayList<String>()
        val landing = AtomicBoolean(false)
        AsyncFileIo.reportDropsTo(
            DropSink { episode ->
                threads += Thread.currentThread().name
                landing.get().also { if (it) reports += episode }
            },
        )
        try {
            saturateThenDrain(heldByOthers = 0) { rejected ->
                assertTrue(reports.isEmpty(), "a write that did not land reported nothing: $reports")
                landing.set(true)
                assertTrue(AsyncFileIo.drain(10_000), "the drain marker starts after the report")
                val said = reports.sumOf { it.dropped }
                assertTrue(said >= rejected, "the $rejected drops were kept, then said: $said in $reports")
                assertEquals(setOf("splice-file-io"), threads.toSet(), "written by the worker that owns the file")
                reports.clear()
                assertTrue(AsyncFileIo.drain(10_000))
                assertTrue(reports.isEmpty(), "an episode already written is not written again: $reports")
            }
        } finally {
            AsyncFileIo.reportDropsTo(null)
        }
    }

    private fun holdRepeatedFileWrites() {
        val tracked = Path.of("perf-admission-rejection.jsonl")
        assertTrue(AsyncFileIo.submitFor(tracked) {})
        assertTrue(AsyncFileIo.submitFor(tracked) {})
    }

    private fun assertRejectedFileRow() {
        val file = Path.of("perf-admission-rejection.jsonl")
        assertTrue(!AsyncFileIo.submitFor(file) {}, "a saturated lane must refuse the file row")
        val settle = AsyncFileIo.settleFile(file, timeoutMs = 0)
        assertTrue(!settle.settled, "the rows accepted before the refused one are still to run")
        assertTrue(settle.lostAtMs != null, "the refused row is lost")
        assertEquals(
            listOf(file.toAbsolutePath().normalize()),
            AsyncFileIo.pendingUnder(Path.of(".")).paths,
            "a rejected replacement must not hide earlier accepted writes to the same path",
        )
    }

    private fun assertAcceptedFileRow() {
        val lost = Path.of("perf-admission-rejection.jsonl")
        assertTrue(AsyncFileIo.submitFor(lost) {}, "the next file row can be accepted after the lane drains")
        assertTrue(!AsyncFileIo.awaitFile(lost), "the earlier rejected row remains visible as lost")
        val healthy = Path.of("perf-admission-healthy.jsonl")
        assertTrue(AsyncFileIo.submitFor(healthy) {})
        assertTrue(AsyncFileIo.awaitFile(healthy), "an unrelated file still settles")
    }

    private companion object {
        const val OTHER_CALLER_DELAY_MS = 50L

        // splice.storage.io.AsyncFileIo.MAX_PENDING_TASKS, which is private there.
        const val MAX_PENDING_TASKS = 2_048
    }
}
