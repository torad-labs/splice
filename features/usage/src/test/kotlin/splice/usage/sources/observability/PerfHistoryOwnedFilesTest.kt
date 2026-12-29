package splice.usage.sources.observability

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfScope
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path

class PerfHistoryOwnedFilesTest {
    @Test
    fun `a checkpoint deletes the recorder's expired files and leaves files it did not write`(@TempDir root: Path) {
        val now = 40L * PERF_DAY_MS
        val expired = listOf("minute-60000.json", "hour-0.json").map { root.resolve(it) }
        val retained = root.resolve("hour-${now - 2 * PERF_DAY_MS}.json")
        // No suffix, a padded number, and a time no minute starts at: names the recorder never gives a file.
        val names = listOf("minute-123", "hour-0", "minute-00060000.json", "minute-123.json")
        val unrelated = names.map { root.resolve(it) }
        (expired + listOf(retained) + unrelated).forEach { Files.writeString(it, "kept by hand") }
        val folder = Files.createDirectory(root.resolve("minute-120000.json"))

        PerfAggregateStore(root, PerfIdentity("boot", "build", "1", "config"), WallClock { now }).use { store ->
            assertTrue(store.append(finished(now, 3)))
            assertTrue(AsyncFileIo.awaitFile(root.resolve("checkpoint.json")))

            val touched = unrelated.filterNot { Files.exists(it) }
            assertEquals(emptyList<Path>(), touched, "files the recorder did not write")
            assertTrue(Files.exists(folder), "a folder is not a history file")
            assertEquals(emptyList<Path>(), expired.filter { Files.exists(it) }, "expired history")
            assertTrue(Files.exists(retained), "history inside the 35 days")
            val route = PerfQueryRoute(PerfStores(history = store), now + PERF_MINUTE_MS)
            val reply = route.ask("/api/perf/summary?contract=1&source=history&from=$now&until=${now + PERF_MINUTE_MS}")
            assertEquals("3", JsonScalars.str(reply.getValue("counts").jsonObject, "completions"))
        }
    }

    private fun finished(from: Long, count: Long): PerfAggregateSnapshot {
        val until = from + PERF_MINUTE_MS
        val scope = PerfScope(head = "test")
        val point = PerfAggregatePoint("requests_finished", scope, from, until, count, count.toDouble(), 1.0, 1.0)
        val identity = PerfIdentity("boot", "build", "1", "config")
        return PerfAggregateSnapshot(identity, from, until, listOf(point), PerfCoverage(from, until, PERF_MINUTE_MS))
    }
}
