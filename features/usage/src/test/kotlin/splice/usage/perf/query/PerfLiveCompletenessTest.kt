package splice.usage.perf.query

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfRecorder
import splice.core.perf.observation.PerfScope
import splice.core.util.ElapsedClock
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.observability.aggregate.PerfAccumulator
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.PerfRowsSource

/** What the recorder itself reports of ordinary traffic, read through a query. */
class PerfLiveCompletenessTest {
    private val identity = PerfIdentity("boot", "build", "1", "config")
    private val scope = PerfScope(head = "h")
    private var now = 60_000L
    private var wall = 60_000L

    @Test
    fun `whole minutes of ordinary traffic are complete, a late bill included`() {
        PerfAccumulator(identity).use { accumulator ->
            val recorder = recorder(accumulator)
            val request = recorder.request(scope, now, wall)
            advance(70_000)
            request.finish("ok")
            advance(1_000)
            recorder.emit(scope, PerfEventKind.SELF_COST)
            request.usage(mapOf("output_tokens" to 2.0))
            advance(70_000)
            recorder.emit(scope, PerfEventKind.SELF_COST)

            assertComplete(accumulator, 120_000, 180_000)
        }
    }

    @Test
    fun `whole minutes after a sleep are complete while the recorder still holds those before it`() {
        PerfAccumulator(identity).use { accumulator ->
            val recorder = recorder(accumulator)
            recorder.emit(scope, PerfEventKind.PROTOCOL_PROGRESS, mapOf("upstream_events" to 1.0))
            advance(30_000)
            wall += 3_600_000
            repeat(4) {
                recorder.emit(scope, PerfEventKind.PROTOCOL_PROGRESS, mapOf("upstream_events" to 1.0))
                advance(50_000)
            }

            assertComplete(accumulator, 3_720_000, 3_780_000)
        }
    }

    private fun recorder(accumulator: PerfAccumulator): PerfRecorder =
        PerfRecorder(identity, accumulator, ElapsedClock { now }, WallClock { wall })

    private fun advance(ms: Long) {
        now += ms
        wall += ms
    }

    private fun assertComplete(accumulator: PerfAccumulator, from: Long, until: Long) {
        val service = PerfQueryService(object : PerfQuerySources {
            override fun heads(): Set<String> = setOf("h")
            override fun rows(head: String): PerfRowsSource? = null
            override fun live(): PerfAggregateSnapshot = accumulator.snapshot()
        })
        service.use {
            val result: JsonObject = it.summary(PerfQuery(from, until, source = "live"))
            try {
                assertEquals("ok", JsonScalars.str(result, "status"), result["coverage"].toString())
                assertEquals("true", JsonScalars.str(result.getValue("coverage").jsonObject, "complete"))
                assertEquals((until - from).toString(), JsonScalars.str(result, "observed_duration_ms"))
            } finally {
                PerfWorkBudget.release(result)
            }
        }
    }
}
