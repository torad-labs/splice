package splice.usage.sources.observability

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfScope
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class PerfHistoryFoldTest {
    private val identity = PerfIdentity("boot", "build", "1", "config")
    private val now = 27L * PERF_HOUR_MS

    @Test
    fun `minutes whose histograms differ in shape stay minutes instead of becoming one false hour`(
        @TempDir root: Path,
    ) {
        seed(root, 0, points = listOf(finished(0, listOf(1L))))
        seed(root, PERF_MINUTE_MS, points = listOf(finished(PERF_MINUTE_MS, listOf(2L, 3L))))

        PerfAggregateStore(root, identity, WallClock { now }).use { store ->
            checkpoint(store, root)

            assertFalse(Files.exists(root.resolve("hour-0.json")), "two shapes were added into one histogram")
            assertTrue(Files.exists(minute(root, 0)) && Files.exists(minute(root, 1)), "the minutes were removed")
            val route = PerfQueryRoute(PerfStores(history = store), now)
            val reply = route.ask("/api/perf/summary?contract=1&source=history&from=0&until=$PERF_HOUR_MS")
            assertTrue("history_read_error" in route.issues(reply), reply.toString())
        }
    }

    @Test
    fun `an hour whose boots and issues outgrow the fold is given up before its last minutes are read`(
        @TempDir root: Path,
    ) {
        // Sixty boots of one minute, each with a 40 KiB problem and no measurement: 2.4 MiB of text against 2 MiB.
        repeat(60) { index ->
            val issue = PerfIssue("late_observation_expired", "accumulator", detail = "x".repeat(40 * 1_024))
            seed(root, index * PERF_MINUTE_MS, identity.copy(bootId = "boot-$index"), listOf(issue))
        }
        val opened = CopyOnWriteArrayList<Path>()
        val disk = FaultyDisk(
            object : DiskFaults() {
                override fun opened(file: Path) {
                    opened.add(file)
                }
            },
        )

        PerfAggregateStore(disk.path(root), identity, WallClock { now }).use { store ->
            checkpoint(store, disk.path(root))

            assertTrue(minute(root, 0) in opened, "the hour was never tried")
            assertFalse(minute(root, 59) in opened, "every minute was read into the fold")
            val kept = (0 until 60).count { Files.exists(minute(root, it)) }
            assertEquals(60, kept, "minutes of an hour that did not fold")
            val until = now + PERF_MINUTE_MS
            val route = PerfQueryRoute(PerfStores(history = store), until)
            val reply = route.ask("/api/perf/summary?contract=1&source=history&from=$now&until=$until")
            assertEquals("1", JsonScalars.str(reply.getValue("counts").jsonObject, "completions"))
        }
    }

    @Test
    fun `one problem repeated over widening times leaves room to name another`(@TempDir root: Path) {
        val first = listOf(0L to 10L, 1L to 6L, 1L to 7L, 1L to 8L, 1L to 9L, 2L to 6L, 2L to 7L).map(::late)
        // The narrow one is the eighth kept. The wide one then widens it onto the first, which already spans it.
        val round = listOf(late(4L to 6L), late(0L to 10L).copy(detail = "again"))
        val rounds = List(40) { round }.flatten()
        val other = PerfIssue("writer_open_failed", "accumulator", fromMs = 0, untilMs = 10)
        listOf(first + rounds, rounds, rounds, rounds + other).forEachIndexed { index, issues ->
            seed(root, index * PERF_MINUTE_MS, issues = issues)
        }

        PerfAggregateStore(root, identity, WallClock { PERF_HOUR_MS }).use { store ->
            val route = PerfQueryRoute(PerfStores(history = store), PERF_HOUR_MS)
            val reply = route.ask("/api/perf/summary?contract=1&source=history&from=0&until=$PERF_HOUR_MS")
            val codes = route.issues(reply)
            assertTrue("writer_open_failed" in codes, codes.toString())
            assertFalse("coverage_issue_limit" in codes, codes.toString())
        }
    }

    private fun late(time: Pair<Long, Long>): PerfIssue =
        PerfIssue("late_observation_expired", "accumulator", fromMs = time.first, untilMs = time.second)

    private fun minute(root: Path, index: Int): Path = root.resolve("minute-${index * PERF_MINUTE_MS}.json")

    /** Records the current minute, which also folds the oldest hour there is. */
    private fun checkpoint(store: PerfAggregateStore, directory: Path) {
        val until = now + PERF_MINUTE_MS
        val coverage = PerfCoverage(now, until, PERF_MINUTE_MS)
        val points = listOf(finished(now, listOf(1L)))
        assertTrue(store.append(PerfAggregateSnapshot(identity, now, until, points, coverage)))
        assertTrue(AsyncFileIo.awaitFile(directory.resolve("checkpoint.json")))
    }

    private fun finished(from: Long, buckets: List<Long>): PerfAggregatePoint {
        val scope = PerfScope(head = "test")
        val count = buckets.sum()
        val until = from + PERF_MINUTE_MS
        return PerfAggregatePoint("requests_finished", scope, from, until, count, count.toDouble(), 1.0, 1.0, buckets)
    }

    private fun seed(
        root: Path,
        from: Long,
        boot: PerfIdentity = identity,
        issues: List<PerfIssue> = emptyList(),
        points: List<PerfAggregatePoint> = emptyList(),
    ) {
        val until = from + PERF_MINUTE_MS
        val coverage = PerfCoverage(from, until, PERF_MINUTE_MS, issues)
        val snapshot = PerfAggregateSnapshot(boot, from, until, points, coverage)
        val file = PerfHistoryFile(resolutionMs = PERF_MINUTE_MS, fromMs = from, snapshots = listOf(snapshot))
        Files.writeString(root.resolve("minute-$from.json"), Json.encodeToString(file))
    }
}
