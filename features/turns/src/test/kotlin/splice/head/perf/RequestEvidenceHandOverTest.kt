// The coverage lock asked from OUTSIDE the JVM that holds it. The next daemon is another process, and only another
// process can tell whether the retiring one let coverage.lock go: inside one JVM a second holder is refused by the
// JVM's own table, whatever the kernel holds. The other process is a second JVM on this test's classpath, running
// the product's own writer (EvidenceSuccessor), so the test needs nothing beyond the JDK that runs it.
package splice.head.perf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfLinks
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfScope
import splice.core.perf.observation.PerfStamp
import splice.storage.io.AsyncFileIo
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

private const val SETTLE_MS = 30_000L
private const val COVERED = "covered"
private const val REFUSED = "refused"

/** The next daemon: starts coverage of the folder in args[0], writes one checkpoint and prints whether it landed. */
internal object EvidenceSuccessor {
    @JvmStatic
    fun main(args: Array<String>) {
        val directory = Path.of(args[0])
        RequestEvidenceFiles(directory).use { files ->
            val covered = files.startCoverage("test", "next") && files.checkpointCoverage() &&
                AsyncFileIo.awaitDirectory(directory, SETTLE_MS)
            println(if (covered) COVERED else REFUSED)
            System.out.flush()
        }
    }
}

class RequestEvidenceHandOverTest {
    /** f5:216. A close whose writes outlast its wait used to queue one more task to let the lock go. A full lane
     *  refused that task, and then nothing was left to let it go for as long as the retiring daemon lived. */
    @Test
    fun `the next daemon covers evidence after the last one closed against a full file lane`(@TempDir directory: Path) {
        val retiring = RequestEvidenceFiles(directory)
        assertTrue(retiring.startCoverage("test", "retiring"))
        assertTrue(retiring.checkpointCoverage())
        assertTrue(AsyncFileIo.awaitDirectory(directory, SETTLE_MS), "the retiring daemon's checkpoint did not land")
        assertEquals(REFUSED, successor(directory), "the retiring daemon holds the coverage lock while it writes")

        val laneHeld = CountDownLatch(1)
        val ran = Semaphore(0)
        var fillers = 0
        try {
            assertTrue(AsyncFileIo.submit { laneHeld.await() }, "the task that holds the lane was refused")
            assertTrue(retiring.forHead("test").record(arrival()), "the write the close waits for was refused")
            while (AsyncFileIo.submit { ran.release() }) fillers++
            retiring.close(settleMs = 1L)
        } finally {
            // The lane is process-wide: a failure above must not leave it held for every later test in this JVM.
            laneHeld.countDown()
        }
        // The lane runs in order, so the retiring daemon's write ran before the last of these.
        assertTrue(ran.tryAcquire(fillers, SETTLE_MS, TimeUnit.MILLISECONDS), "the file lane did not drain")

        assertEquals(COVERED, successor(directory), "the closed daemon still holds the coverage lock")
    }

    private fun arrival(): PerfObservation = PerfObservation(
        PerfStamp("arrival", PerfIdentity("test", "build", "version", "config"), 1L, 1L),
        PerfScope(head = "test"),
        PerfEventKind.REQUEST_ARRIVED,
        links = PerfLinks(requestId = "request"),
    )

    /** What the next daemon's process prints. A JVM may print launcher notices on the merged stream first. */
    private fun successor(directory: Path): String? {
        val child = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            EvidenceSuccessor::class.java.name,
            directory.toString(),
        ).redirectErrorStream(true).start()
        val verdict = child.inputStream.bufferedReader().let { reader -> generateSequence(reader::readLine) }
            .map(String::trim)
            .firstOrNull { it == COVERED || it == REFUSED }
        assertTrue(child.waitFor(SETTLE_MS, TimeUnit.MILLISECONDS), "the next daemon's process did not end")
        return verdict
    }
}
