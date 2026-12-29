package splice.observability.export

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfMetricRegistry
import splice.core.perf.observation.PerfTotalsSource
import splice.core.util.WallClock

class ExportScrapeTest {
    /**
     * The live daemon on Dec 16, 2026 answered 503 `oversize` from 18:13 on: enough heads, models and outcomes made
     * the histograms alone pass 256 KiB, and one byte over refused the whole scrape.
     */
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a busy daemon's scrape answers within the cap and says how many series it left out`() {
        val snapshot = ScrapeFixtures.busyDaemon()
        PerfExports(PerfExportConfig(prometheus = true), ExportFixtures.identity, PerfTotalsSource { snapshot })
            .use { exports ->
                assertTrue(exports.flush())
                exports.scrape().use { scrape ->
                    assertTrue(scrape.available, scrape.state)
                    val lines = scrape.text.lines()
                    val bytes = scrape.text.toByteArray(Charsets.UTF_8).size
                    assertTrue(bytes <= PerfScrapeLimits.MAX_SCRAPE_TEXT_BYTES, "$bytes bytes")
                    // Every counter and gauge is present, with its exact value.
                    val finished = lines.count { it.startsWith("splice_requests_finished_total{") }
                    assertEquals(ScrapeFixtures.SERIES, finished)
                    assertEquals(ScrapeFixtures.SERIES, lines.count { it.startsWith("splice_requests_live{") })
                    assertTrue(lines.contains(ScrapeFixtures.BUSIEST_COUNTER_LINE), "busiest counter missing")
                    // The busiest histogram series is kept whole; quieter ones give way.
                    val busiest = "splice_arrival_to_terminal_seconds_bucket{${ScrapeFixtures.BUSIEST_LABELS},"
                    assertEquals(PerfMetricRegistry.durationBoundsMs().size + 1, lines.count { it.startsWith(busiest) })
                    val kept = lines.count { it.startsWith("splice_arrival_to_terminal_seconds_count{") } +
                        lines.count { it.startsWith("splice_upstream_gap_seconds_count{") }
                    val omitted = 2 * ScrapeFixtures.SERIES - kept
                    assertTrue(omitted > 0, "fixture should not fit whole")
                    assertTrue(lines.contains("splice_export_omitted_series $omitted"), "omitted count missing")
                    // A histogram is never cut: each kept series has all its buckets, its sum and its count.
                    val buckets = lines.count { it.contains("_seconds_bucket{") }
                    assertEquals(kept * (PerfMetricRegistry.durationBoundsMs().size + 1), buckets)
                }
                ExportStatusRead(exports).use { status ->
                    val scrape = status.value.getValue("prometheus").jsonObject
                    assertEquals(JsonPrimitive("ready"), scrape["state"])
                    assertEquals(0L, scrape.getValue("render_oversize").jsonPrimitive.long)
                    assertTrue(scrape.getValue("omitted_series").jsonPrimitive.long > 0)
                }
            }
    }

    @Test
    fun `unsampled stale and closed snapshots never report available`() {
        var now = 1_000L
        PrometheusScrapes(true, WallClock { now }).use { scrapes ->
            scrapes.scrape().use { assertEquals("unsampled", it.state) }
            assertTrue(scrapes.publish(ExportPoints.of(ExportFixtures.snapshot().points), 0, 60_000))
            now += PerfScrapeLimits.MAX_SCRAPE_AGE_MS + 1
            scrapes.scrape().use { stale ->
                assertFalse(stale.available)
                assertEquals("stale", stale.state)
                assertTrue(stale.text.contains("unavailable"))
            }
            assertEquals(JsonPrimitive(PerfScrapeLimits.MAX_SCRAPE_AGE_MS + 1), scrapes.status()["sample_age_ms"])
            scrapes.close()
            scrapes.scrape().use { assertEquals("closed", it.state) }
        }
    }
}

internal object ScrapeFixtures {
    // The live daemon's mix on Dec 16, 2026: seven heads' models, four outcomes, two streaming modes.
    private val models = listOf(
        "gpt-6.3-astra", "gpt-6.2-sol", "claude-opus-5-5", "claude-fable-5-2", "gpt-6.1-terra", "claude-sonnet-5-5",
        "gpt-6.2-astra", "claude-haiku-5-5", "gpt-6-luna", "Inkwell-2-Small", "grok-4.7", "deepseek-flash",
    )
    private val outcomes = listOf("good", "bad", "cancelled", "unknown")
    private val scopes = models.flatMap { model ->
        outcomes.flatMap { outcome ->
            listOf(true, false).map { streaming ->
                ExportFixtures.scope.copy(
                    head = model.substringBefore('-'),
                    model = model,
                    transport = "http",
                    streaming = streaming,
                    outcome = outcome,
                )
            }
        }
    }
    val SERIES = scopes.size

    // OpenTelemetry attributes render in key order.
    const val BUSIEST_LABELS =
        "head=\"gpt\",model=\"gpt-6.3-astra\",outcome=\"good\",streaming=\"true\",transport=\"http\",work=\"client\""
    const val BUSIEST_COUNTER_LINE = "splice_requests_finished_total{$BUSIEST_LABELS} 5000.0"

    fun busyDaemon(): PerfAggregateSnapshot {
        val bounds = PerfMetricRegistry.durationBoundsMs()
        val points = scopes.flatMapIndexed { i, scope ->
            val count = if (i == 0) 5_000L else 10L + i
            val buckets = List(bounds.size + 1) { if (it == bounds.size / 2) count else 0L }
            listOf("arrival_to_terminal_ms", "upstream_gap_ms").map {
                PerfAggregatePoint(it, scope, 0, 60_000, count, count * 100.0, 100.0, 100.0, buckets)
            } + PerfAggregatePoint("requests_finished", scope, 0, 60_000, count, count.toDouble(), 1.0, 1.0) +
                PerfAggregatePoint("requests_live", scope, 0, 60_000, 1, 1.0, 1.0, 1.0, last = 1.0)
        }
        return ExportFixtures.snapshot().copy(points = points)
    }
}
