package splice.observability.export

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfMetricRegistry

class ExportPopulationTest {
    @Test
    fun `source totals render the same counter every sample and merge scopes that project together`() {
        val point = ExportFixtures.snapshot(7).points.single()
        val text = requireNotNull(PrometheusText.render(ExportPoints.of(listOf(point)), 0)).text
        assertEquals(text, requireNotNull(PrometheusText.render(ExportPoints.of(listOf(point)), 0)).text)
        assertTrue(text.contains("splice_requests_finished_total{"))
        assertTrue(text.contains("} 7.0\n"))
        val otlp = OtlpMetricData.of(ExportPoints.of(listOf(point))).single()
        assertEquals(7.0, otlp.doubleSumData.points.single().value)
        // An opaque model id is not exportable; its count joins the series without a model label.
        val opaque = point.copy(
            scope = point.scope.copy(model = "deadbeefdeadbeefdeadbeefdeadbeef"),
            count = 2,
            sum = 2.0,
        )
        val unlabelled = point.copy(scope = point.scope.copy(model = null), count = 1, sum = 1.0)
        assertEquals(3L, ExportPoints.of(listOf(opaque, unlabelled)).single().count)
    }

    @Test
    fun `seconds histogram retains exact count sum and disjoint buckets`() {
        val bounds = PerfMetricRegistry.durationBoundsMs()
        val buckets = MutableList(bounds.size + 1) { 0L }
        buckets[bounds.indexOf(250.0)] = 2
        buckets[bounds.indexOf(1_000.0)] = 1
        val point = PerfAggregatePoint(
            "arrival_to_terminal_ms", ExportFixtures.scope, 0, 60_000, 3, 1_500.0, 250.0, 1_000.0, buckets,
        )
        val data = OtlpMetricData.of(listOf(point)).single()
        val exported = data.histogramData.points.single()
        assertEquals("splice_arrival_to_terminal_seconds", data.name)
        assertEquals("s", data.unit)
        assertEquals(3L, exported.count)
        assertEquals(1.5, exported.sum)
        assertEquals(buckets, exported.counts)
        assertEquals(bounds.map { it / 1_000 }, exported.boundaries)
        val text = requireNotNull(PrometheusText.render(listOf(point), 0)).text
        assertTrue(text.contains("le=\"+Inf\"} 3.0"))
        assertTrue(text.contains("_sum{head=\"test\""))
    }

    @Test
    fun `identifiers and URLs never become labels`() {
        val bad = ExportFixtures.snapshot().points.single().copy(
            scope = ExportFixtures.scope.copy(
                head = "https://secret.invalid",
                model = "deadbeefdeadbeefdeadbeefdeadbeef",
            ),
        )
        val text = requireNotNull(PrometheusText.render(ExportPoints.of(listOf(bad)), 0)).text
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("deadbeef"))
    }
}
