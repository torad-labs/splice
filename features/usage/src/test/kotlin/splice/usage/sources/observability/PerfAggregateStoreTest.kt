package splice.usage.sources.observability

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import java.nio.file.Files
import java.nio.file.Path

class PerfAggregateStoreTest {
    private val identity = PerfIdentity("boot-a", "build-a", "1", "config-a")
    private val minute = 60_000L

    @Test
    fun `repeated cumulative checkpoints replace and older commits cannot roll back retained totals`(
        @TempDir directory: Path,
    ) {
        val store = PerfAggregateStore(directory, identity, WallClock { 200_000L })
        append(store, directory, snapshot(minute, 2, 90_000L))
        append(store, directory, snapshot(minute, 5, 110_000L))
        append(store, directory, snapshot(minute, 5, 110_000L))
        append(store, directory, snapshot(minute, 2, 90_000L))
        val result = store.read(minute, 120_000L)
        try {
            assertEquals(5L, result.snapshots.flatMap { it.points }.sumOf { it.count })
            assertEquals(50.0, result.snapshots.flatMap { it.points }.sumOf { it.sum })
        } finally {
            PerfWorkBudget.release(result)
        }
        assertEquals(4L, store.status().written)
        store.close()
        val offline = PerfAggregateStore(directory, identity.copy(bootId = "boot-b"), WallClock { 200_000L })
        val reopened = offline.read(minute, 120_000L)
        try {
            assertEquals(5L, reopened.snapshots.flatMap { it.points }.sumOf { it.count })
        } finally {
            PerfWorkBudget.release(reopened)
        }
    }

    @Test
    fun `older minutes become one hourly rollup without adding repeated checkpoints`(@TempDir directory: Path) {
        var now = 200_000L
        val store = PerfAggregateStore(directory, identity, WallClock { now })
        append(store, directory, snapshot(minute, 2, 100_000L))
        append(store, directory, snapshot(2 * minute, 3, 170_000L))
        now = 27L * PERF_HOUR_MS
        append(store, directory, snapshot(now, 1, now + 1_000))
        val result = store.read(0L, PERF_HOUR_MS)
        try {
            assertEquals(PERF_HOUR_MS, result.resolutionMs)
            assertEquals(5L, result.snapshots.flatMap { it.points }.sumOf { it.count })
        } finally {
            PerfWorkBudget.release(result)
        }
        append(store, directory, snapshot(minute, 9, 110_000L))
        val late = store.read(0L, PERF_HOUR_MS)
        try {
            assertEquals(5L, late.snapshots.flatMap { it.points }.sumOf { it.count })
            assertTrue(late.coverage.issues.any { it.code == "late_checkpoint_expired" })
        } finally {
            PerfWorkBudget.release(late)
        }
        store.close()
    }

    @Test
    fun `an hour too large for one file stays as minutes and the next hour still becomes a rollup`(
        @TempDir directory: Path,
    ) {
        val next = PERF_HOUR_MS
        repeat(60) { index ->
            // The first hour names 4,800 series, more than an hour file holds; the next names 1,300 throughout.
            seed(directory, index * minute, List(80) { "large-$index-$it" })
            seed(directory, next + index * minute, List(1_300) { "next-$it" })
        }
        val now = 27L * PERF_HOUR_MS
        val store = PerfAggregateStore(directory, identity, WallClock { now })

        append(store, directory, snapshot(now, 1, now + 1_000))

        assertTrue(Files.exists(directory.resolve("hour-$next.json")), "the next hour stayed minutes")
        assertTrue(Files.exists(directory.resolve("minute-0.json")), "the oversized hour lost its minutes")
        val folded = store.read(next, next + PERF_HOUR_MS)
        try {
            assertEquals(60L * 1_300 * 2, folded.snapshots.flatMap { it.points }.sumOf { it.count })
        } finally {
            PerfWorkBudget.release(folded)
        }
        // Half of the oversized hour: all of it names more series than one read holds.
        val unfolded = store.read(0, PERF_HOUR_MS / 2)
        try {
            assertTrue(unfolded.coverage.issues.isEmpty(), unfolded.coverage.issues.toString())
            assertEquals(PERF_HOUR_MS / 2, unfolded.coverage.observedMs)
        } finally {
            PerfWorkBudget.release(unfolded)
        }
        store.close()
    }

    @Test
    fun `restart uncertainty and absent intervals remain visible in the period they describe`(
        @TempDir directory: Path,
    ) {
        val store = PerfAggregateStore(directory, identity, WallClock { 200_000L })
        append(store, directory, snapshot(minute, 1, 100_000L))
        val restarted =
            PerfAggregateStore(directory, identity.copy(bootId = "new", build = "new"), WallClock { 200_000L })
        val read = restarted.read(0L, 200_000L)
        try {
            assertTrue(read.coverage.issues.any { it.code == "checkpoint_uncertain" })
            assertFalse(read.coverage.issues.any { it.code == "build_changed" })
            assertTrue(read.coverage.issues.any { it.code == "coverage_gap" })
            assertTrue(read.coverage.observedMs < 200_000L)
        } finally {
            PerfWorkBudget.release(read)
        }
        store.close()
        assertTrue(restarted.openWriter())
        val changed = restarted.read(0L, 200_000L)
        try {
            // A new boot or build is a fact its snapshots carry, not time the recorder missed.
            assertEquals(listOf(identity), changed.snapshots.map { it.identity }.distinct())
            assertTrue(changed.coverage.issues.none { it.code in setOf("build_changed", "boot_changed") })
        } finally {
            PerfWorkBudget.release(changed)
            restarted.close()
        }
    }

    @Test
    fun `an unclean stop marks the time it describes and nothing after the restart`(@TempDir directory: Path) {
        PerfAggregateStore(directory, identity, WallClock { 200_000L }).use { stopped ->
            append(stopped, directory, snapshot(minute, 1, 2 * minute))
            stopped.reportUnflushedPages(1)
        }
        val restart = 10 * PERF_HOUR_MS
        repeat(2) { boot ->
            val now = restart + boot * minute
            PerfAggregateStore(directory, identity.copy(bootId = "boot-$boot"), WallClock { now }).use { store ->
                append(store, directory, snapshot(now, 2, now + minute))
                val after = store.read(now, now + minute)
                try {
                    assertTrue(after.coverage.issues.isEmpty(), after.coverage.issues.toString())
                    assertEquals(minute, after.coverage.observedMs)
                } finally {
                    PerfWorkBudget.release(after)
                }
                val before = store.read(minute, 2 * minute)
                try {
                    val codes = before.coverage.issues.map { it.code }
                    assertEquals(setOf("checkpoint_uncertain", "checkpoint_pages_unflushed"), codes.toSet())
                } finally {
                    PerfWorkBudget.release(before)
                }
            }
        }
    }

    @Test
    fun `issues an older version saved without a time no longer mark every read`(@TempDir directory: Path) {
        seed(directory, minute, listOf("one"))
        val saved = PerfHistoryCheckpoint(
            identity,
            2 * minute,
            clean = true,
            issues = listOf("boot_changed", "disk_evicted").map { PerfIssue(it, HISTORY_SINK, 302) },
        )
        Files.writeString(directory.resolve("checkpoint.json"), Json.encodeToString(saved))
        PerfAggregateStore(directory, identity, WallClock { 200_000L }).use { store ->
            val read = store.read(minute, 2 * minute)
            try {
                assertTrue(read.coverage.issues.isEmpty(), read.coverage.issues.toString())
            } finally {
                PerfWorkBudget.release(read)
            }
        }
    }

    @Test
    fun `many separate troubles keep the recent times exact and are dropped with their history`() {
        val issues = PerfHistoryIssues()
        repeat(10) { hour -> issues.add("disk_evicted", hour * PERF_HOUR_MS, hour * PERF_HOUR_MS + minute) }
        assertEquals(8, issues.list().size)
        assertEquals(10L, issues.list().sumOf { it.count })
        assertTrue(issues.list().none { it.overlaps(8 * PERF_HOUR_MS + minute, 9 * PERF_HOUR_MS) })
        assertTrue(issues.list().any { it.overlaps(0, minute) })
        issues.expire(9 * PERF_HOUR_MS)
        assertEquals(listOf<Long?>(9 * PERF_HOUR_MS), issues.list().map { it.fromMs })
    }

    @Test
    fun `of many separate troubles the two closest together become one`() {
        val issues = PerfHistoryIssues()
        repeat(8) { hour -> issues.add("writer_open_failed", hour * PERF_HOUR_MS, hour * PERF_HOUR_MS + minute) }
        issues.add("writer_open_failed", 4 * PERF_HOUR_MS + 2 * minute, 4 * PERF_HOUR_MS + 3 * minute)

        assertEquals(8, issues.list().size)
        repeat(7) { hour ->
            val healthy = hour * PERF_HOUR_MS + 3 * minute
            assertTrue(issues.list().none { it.overlaps(healthy, (hour + 1) * PERF_HOUR_MS) }, "hour $hour")
        }
    }

    @Test
    fun `what the recorder lost from another minute marks that minute after a restart`(@TempDir directory: Path) {
        val lost = PerfIssue("late_observation_expired", "accumulator", fromMs = minute, untilMs = 2 * minute)
        PerfAggregateStore(directory, identity, WallClock { 200_000L }).use { store ->
            append(store, directory, snapshot(minute, 1, 2 * minute))
            val page = snapshot(2 * minute, 1, 3 * minute)
            append(store, directory, page.copy(coverage = page.coverage.copy(issues = listOf(lost))))
        }
        PerfAggregateStore(directory, identity.copy(bootId = "boot-b"), WallClock { 200_000L }).use { reopened ->
            val codes = listOf(minute, 2 * minute).map { from ->
                val read = reopened.read(from, from + minute)
                try {
                    read.coverage.issues.map { it.code }
                } finally {
                    PerfWorkBudget.release(read)
                }
            }
            assertEquals(listOf(listOf("late_observation_expired"), emptyList<String>()), codes)
        }
    }

    @Test
    fun `a clean offline reader preserves writer identity without inventing its own transition`(@TempDir dir: Path) {
        PerfAggregateStore(dir, identity, WallClock { 120_000L }).use {
            append(it, dir, snapshot(minute, 110, 120_000L))
        }
        val checkpoint = Files.readString(dir.resolve("checkpoint.json"))
        val readerIdentity = PerfIdentity("offline", "unknown", "other-version", "unknown")
        PerfAggregateStore(dir, readerIdentity, WallClock { 120_000L }).use { reader ->
            val read = reader.read(minute, 120_000L)
            try {
                assertTrue(read.coverage.issues.isEmpty(), read.coverage.issues.toString())
                assertEquals(listOf(identity), read.snapshots.map { it.identity }.distinct())
                assertEquals(110L, read.snapshots.flatMap { it.points }.sumOf { it.count })
            } finally {
                PerfWorkBudget.release(read)
            }
        }
        assertEquals(checkpoint, Files.readString(dir.resolve("checkpoint.json")))
    }

    @Test
    fun `failed appends remain failed and malformed retained files are not quiet history`(@TempDir directory: Path) {
        val blocked = directory.resolve("blocked")
        Files.writeString(blocked, "not a directory")
        val failed = PerfAggregateStore(blocked, identity, WallClock { 200_000L })
        assertFalse(failed.append(snapshot(minute, 1, 100_000L)))
        assertEquals(1L, failed.status().dropped)
        assertEquals(0L, failed.status().failed)
        assertEquals(0L, failed.status().written)
        Files.writeString(directory.resolve("minute-60000.json"), "{broken")
        val offline = PerfAggregateStore(directory, identity, WallClock { 200_000L })
        val malformed = offline.read(minute, 120_000L)
        try {
            assertTrue(malformed.coverage.issues.any { it.code == "history_malformed" })
        } finally {
            PerfWorkBudget.release(malformed)
        }
    }

    @Test
    fun `retained history expires offline and oversized checkpoints report refused persistence`(
        @TempDir directory: Path,
    ) {
        val store = PerfAggregateStore(directory, identity, WallClock { 200_000L })
        append(store, directory, snapshot(minute, 1, 100_000L))
        store.close()
        val offline = PerfAggregateStore(directory, identity, WallClock { 40L * PERF_DAY_MS })
        val expired = offline.read(minute, 120_000L)
        try {
            assertTrue(expired.snapshots.isEmpty())
            assertTrue(expired.coverage.issues.any { it.code == "retention_expired" })
        } finally {
            PerfWorkBudget.release(expired)
        }
        val enormous = snapshot(minute, 1, 100_000L).let { value ->
            value.copy(points = List(10_000) { value.points.single() })
        }
        assertFalse(offline.append(enormous))
        assertEquals(1L, offline.status().dropped)
        assertEquals(0L, offline.status().enqueued)
    }

    /** Writes one minute's file as the recorder leaves it, each of [series] counted twice. */
    private fun seed(directory: Path, from: Long, series: List<String>) {
        val points = series.map {
            PerfAggregatePoint(it, PerfScope(head = "representative"), from, from + minute, 2L, 30.0, 10.0, 20.0)
        }
        val coverage = PerfCoverage(from, from + minute, minute)
        val snapshot = PerfAggregateSnapshot(identity, from, from + minute, points, coverage)
        val file = PerfHistoryFile(resolutionMs = PERF_MINUTE_MS, fromMs = from, snapshots = listOf(snapshot))
        Files.writeString(directory.resolve("minute-$from.json"), Json.encodeToString(file))
    }

    private fun append(store: PerfAggregateStore, directory: Path, value: PerfAggregateSnapshot) {
        assertTrue(store.append(value))
        assertTrue(AsyncFileIo.awaitFile(directory.resolve("checkpoint.json")))
    }

    private fun snapshot(from: Long, count: Long, until: Long): PerfAggregateSnapshot = PerfAggregateSnapshot(
        identity,
        from,
        until,
        listOf(
            PerfAggregatePoint(
                "arrival_to_terminal_ms",
                PerfScope(head = "test"),
                from,
                until,
                count,
                count * 10.0,
                10.0,
                10.0,
            ),
        ),
        PerfCoverage(from, until, until - from),
    )
}
