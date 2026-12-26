package splice.observability.aggregate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.observation.PerfEventKind

class PerfTotalsBehaviorTest {
    /**
     * Dec 16, 2026: with no minute page reaching history, the minute cells filled and refused 11.3 million of 12.7
     * million values. Totals are counted beside the cells, so they stay exact while the cells are full and after
     * their minutes expire.
     */
    @Test
    fun `totals stay exact when minute cells are full and after their minutes expire`() {
        ObservationFixture().use { fixture ->
            val models = 40
            val minutes = 150
            repeat(minutes) {
                repeat(models) { model ->
                    val request = fixture.recorder.request(
                        fixture.scope.copy(model = "model-$model"),
                        fixture.now,
                        fixture.wall,
                    )
                    fixture.advance(5)
                    request.finish("ok", mapOf("arrival_to_terminal_ms" to 5.0))
                }
                fixture.advance(60_000L - 5L * models)
            }
            val issues = fixture.accumulator.snapshot().coverage.issues.map { it.code }
            assertTrue("aggregate_overflow" in issues, "fixture should fill the minute cells: $issues")
            val totals = fixture.accumulator.totals().points
            val finished = totals.filter { it.metric == "requests_finished" }
            assertEquals(models, finished.size)
            assertEquals(minutes.toLong() * models, finished.sumOf { it.count })
            val latency = totals.filter { it.metric == "arrival_to_terminal_ms" }
            assertEquals(minutes.toLong() * models, latency.sumOf { it.count })
            assertEquals(minutes.toLong() * models, latency.sumOf { it.buckets.sum() })
            assertTrue(totals.any { it.metric == "requests_live" && it.last == 0.0 }, "gauge reading missing")
        }
    }

    @Test
    fun `totals of ordinary traffic are observed in full`() {
        ObservationFixture().use { fixture ->
            repeat(2) {
                fixture.recorder.emit(fixture.scope, PerfEventKind.PROTOCOL_PROGRESS, mapOf("upstream_events" to 1.0))
                fixture.advance(5_000)
            }
            val coverage = fixture.accumulator.totals().coverage
            assertEquals(5_000L, coverage.observedMs)
            assertEquals(coverage.observedMs, coverage.requestedUntilMs - coverage.requestedFromMs)
        }
    }
}
