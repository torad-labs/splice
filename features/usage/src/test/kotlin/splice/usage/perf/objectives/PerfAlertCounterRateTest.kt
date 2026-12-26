package splice.usage.perf.objectives

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfScope
import splice.core.util.WallClock
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.query.PerfQueryService
import splice.usage.perf.query.PerfQuerySources
import java.nio.file.Path

class PerfAlertCounterRateTest {
    @Test
    fun `a counter rate over its limit fires partway through a minute of steady traffic`(@TempDir tmp: Path) {
        PerfObjectiveStore(tmp.resolve("objectives.json")).use { store ->
            val event = evaluate(store, objectiveSettings(metric = "counters.upstream_bytes.per_s", hold = 0))
            assertEquals("firing", event.text("state"), event.toString())
            assertEquals(200.0, event.number("observed"))
            assertEquals(60_000L, event.obj("window").long("from_ms"))
            assertEquals(120_000L, event.obj("window").long("until_ms"))
            assertEquals(30_500L, event.long("window_lag_ms"))
        }
    }

    @Test
    fun `a rule window that is no whole number of minutes takes in the minute it begins in`(@TempDir tmp: Path) {
        PerfObjectiveStore(tmp.resolve("objectives.json")).use { store ->
            val settings = objectiveSettings(metric = "counters.upstream_bytes.per_s", hold = 0)
                .replace("\"window_ms\":60000", "\"window_ms\":90000")
            val event = evaluate(store, settings)
            assertEquals("firing", event.text("state"), event.toString())
            assertEquals(150.0, event.number("observed"))
            assertEquals(0L, event.obj("window").long("from_ms"))
            assertEquals(1.0, event.obj("coverage").number("fraction"))
        }
    }

    private fun evaluate(store: PerfObjectiveStore, settings: String) =
        PerfQueryService(SteadyBytes(), clock = WallClock { 150_500 }).use { query ->
            assertEquals("ok", takeReply(store.update(Json.parseToJsonElement(settings).jsonObject)).text("status"))
            PerfAlertEngine(query, store, PerfAlertDelivery { false }).use { engine ->
                takeReply(engine.evaluate(150_500)).event()
            }
        }

    /** 100 bytes a second in the first minute, 200 in the second, and a third minute still open at 150 s. */
    private class SteadyBytes : PerfQuerySources {
        override fun heads(): Set<String> = setOf("h")
        override fun rows(head: String): PerfRowsSource? = null
        override fun live(): PerfAggregateSnapshot = PerfAggregateSnapshot(
            PerfIdentity("boot", "build", "v", "config"),
            0,
            150_001,
            listOf(bytes(0, 60_000, 6_000.0), bytes(60_000, 120_000, 12_000.0), bytes(120_000, 150_001, 6_000.0)),
            PerfCoverage(0, 150_000, 150_000),
        )

        private fun bytes(from: Long, until: Long, sum: Double): PerfAggregatePoint =
            PerfAggregatePoint("upstream_bytes", PerfScope(head = "h"), from, until, 10, sum, 1.0, sum)
    }
}
