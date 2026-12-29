package splice.usage.observability

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfRecorder
import splice.core.perf.observation.PerfScope
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.observability.export.PerfExportConfig
import splice.observability.export.PerfExports
import splice.observability.runtime.PerfWorkPhase
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import splice.usage.sources.PerfSourceFiles
import java.nio.file.Path

/**
 * Dec 16, 2026: four minutes after a restart with `prometheus_enabled = true`, the exporter's minute ledger held about
 * 5 MB of the shared 16 MiB work budget for good. Every history checkpoint after 18:14 was refused for memory, so no
 * minute reached history and the accumulator refused 90% of what it was given.
 */
class PerfExportHistoryTest {
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `with Prometheus on, a busy daemon keeps every minute in history and its scrape counts every request`(
        @TempDir root: Path,
    ) {
        ExportHistoryFixture(root).use { fixture ->
            val atRest = PerfWorkBudget.retainedBytes()
            repeat(MINUTES) { fixture.busyMinute(it + 1) }
            // Everything the exporter keeps between samples is its latest scrape text and status sample.
            val held = PerfWorkBudget.retainedBytes() - atRest
            assertTrue(held <= EXPORT_RETAINED_BYTES, "exporter holds $held bytes of shared work budget")
            repeat(MINUTES) { assertEquals(SCOPES.size.toLong(), fixture.finishedInHistory(it + 1)) }
            assertEquals(0L, fixture.history.status().dropped)
            val issues = fixture.collection.snapshot().coverage.issues.map { it.code }
            assertTrue("aggregate_overflow" !in issues, issues.toString())
            fixture.exports.scrape().use { scrape ->
                assertTrue(scrape.available, scrape.state)
                val finished = scrape.text.lines().filter { it.startsWith("splice_requests_finished_total{") }
                assertEquals(MINUTES * SCOPES.size.toDouble(), finished.sumOf { it.substringAfterLast(' ').toDouble() })
            }
        }
    }

    private class ExportHistoryFixture(root: Path) : AutoCloseable {
        private val paths = StatePaths(baseOverride = root)
        private var now = 60_000L
        private val clock = WallClock { now }
        private val elapsed = ElapsedClock { now }
        private val identity = PerfIdentity("export-boot", "export-build", "1", "config")
        private val cleanup = PerfCleanup(LogSink {})
        private val config = PerfConfigHistory(paths.perfConfigurationFile)
        val collection = PerfCollection(paths, identity, setOf("gpt"), PerfSourceFiles(paths), true, clock, elapsed)
        val history = collection.sources(config).history()
        val exports = PerfExports(PerfExportConfig(prometheus = true), identity, collection, clock)
        private val recorder = PerfRecorder(identity, collection.fanout(exports), elapsed, clock)

        init { collection.start() }

        /** One minute of the live mix: every model and outcome finishes a request, sampled and checkpointed. */
        fun busyMinute(minute: Int) {
            SCOPES.forEachIndexed { i, (scope, outcome) ->
                now = minute * 60_000L + i * 100L
                val request = recorder.request(scope, now, now)
                now += 50
                request.finish(outcome, mapOf("arrival_to_terminal_ms" to 50.0))
                // The live exporter samples every five seconds.
                if (i % 4 == 0) exports.flush()
            }
            now = minute * 60_000L + 59_000L
            exports.flush()
            repeat(3) { checkpoint() }
        }

        fun finishedInHistory(minute: Int): Long {
            val from = minute * 60_000L
            val result = history.read(from, from + 60_000L)
            return try {
                result.snapshots.flatMap { it.points }.filter { it.metric == "requests_finished" }.sumOf { it.count }
            } finally {
                PerfWorkBudget.release(result)
            }
        }

        private fun checkpoint() {
            // As the live producer does: the last checkpoint gives the phase back a moment after its file is there.
            runBlocking { PerfWorkPhase.checkpoint() }.use { collection.checkpoint(it) }
            AsyncFileIo.awaitFile(paths.perfAggregatesDir.resolve("checkpoint.json"))
        }

        override fun close() {
            exports.close()
            collection.closePersistence(cleanup)
            collection.close()
            config.close()
        }
    }
}

private const val MINUTES = 15

// The retained scrape text (two bytes a character plus 4 KiB) and one 64 KiB status sample.
private const val EXPORT_RETAINED_BYTES = 2L * 256 * 1_024 + 4_096 + 64 * 1_024

// The live daemon's mix on Dec 16, 2026: twelve models, four outcomes.
private val SCOPES = listOf(
    "gpt-6.3-astra", "gpt-6.2-sol", "claude-opus-5-5", "claude-fable-5-2", "gpt-6.1-terra", "claude-sonnet-5-5",
    "gpt-6.2-astra", "claude-haiku-5-5", "gpt-6-luna", "Inkwell-2-Small", "grok-4.7", "deepseek-flash",
).flatMap { model ->
    listOf("ok", "upstream_failed", "client_abort", "?").map { PerfScope(head = "gpt", model = model) to it }
}
