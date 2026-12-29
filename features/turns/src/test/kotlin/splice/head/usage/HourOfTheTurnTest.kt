// The hourly figures count a turn once its line is in the request log, which can be later than the turn ended: its line
// waits its turn on a busy disk. A turn that ended just before the hour and was written just after it was counted in the
// next hour, while its own line, and so every figure read from the log, puts it in the hour it ended in.
package splice.head.usage

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.TurnPrice
import splice.core.util.WallClock
import splice.head.headDeps
import splice.head.headStores
import splice.head.perf.PerfStats
import splice.head.withBookedHead
import splice.storage.io.AsyncFileIo
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val AN_HOUR_MS = 3_600_000L

class HourOfTheTurnTest {
    private val hour = System.currentTimeMillis() / AN_HOUR_MS * AN_HOUR_MS
    private val now = AtomicLong(hour + AN_HOUR_MS - 1_000)
    private val clock = WallClock { now.get() }

    @Test
    fun `a turn written after the hour it ended in is counted in that hour`(@TempDir tmp: Path) = runBlocking {
        val file = tmp.resolve("perf.jsonl")
        val economics = EconomicsStore(tmp.resolve("economics.json"), TurnPrice(null), clock)
        val stores = headStores(tmp, economics).copy(perfStats = PerfStats(file, clock))

        withBookedHead(headDeps(tmp).copy(stores = stores)) {
            writtenLate(file) { turn() }
        }

        assertEquals(listOf(hour), economics.read().filter { it.turns > 0 }.map { it.hour })
    }

    /** Runs [work] while the disk takes nothing, and lets the disk go on once the hour has passed. */
    private suspend fun writtenLate(file: Path, work: suspend () -> Unit) {
        val release = CountDownLatch(1)
        assertTrue(AsyncFileIo.submit { release.await() })
        try {
            work()
            withTimeout(30.seconds) {
                while (AsyncFileIo.pendingUnder(file).count == 0) delay(10.milliseconds)
            }
            now.addAndGet(2_000)
        } finally {
            release.countDown()
        }
        assertTrue(AsyncFileIo.awaitFile(file))
    }
}
