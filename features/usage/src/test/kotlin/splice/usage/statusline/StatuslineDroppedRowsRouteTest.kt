// NEW: Dec 29, 2026 — a perf log with a torn line, from the file to the drawn status line: the reader that dropped the
// row, the route that hands its count on, and the mark a person sees beside a figure that is short.
package splice.usage.statusline

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelRates
import splice.head.perf.PerfStats
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadStatusline
import splice.usage.UsageHeadWarn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import splice.usage.sources.PerfStatsSource
import java.nio.file.Files
import java.nio.file.Path

private const val PRICED_ROW = """{"ts":1789614116929,"model":"grok-4.6","outcome":"ok","session":"a6b15bd7",""" +
    """"in_tokens":2000000,"out_tokens":0,"cached_tokens":0,"cache_write_tokens":0}"""

// What a torn append leaves in the file: a run of NULs where a row should be.
private val TORN_ROW = "\u0000".repeat(64)

class StatuslineDroppedRowsRouteTest {
    @TempDir
    lateinit var tmp: Path

    private val catalog = ModelCatalog(
        discoveryPrefix = "claude-grok--",
        models = listOf(
            ModelEntry(
                id = "grok-4.6",
                contextWindow = 256_000,
                rates = ModelRates(input = 1.0, cacheRead = 1.0, output = 1.0),
            ),
        ),
        defaultContextWindow = 256_000,
        pinnedModel = "grok-4.6",
    )

    /** A head whose perf log holds [rows]. */
    private fun headOver(key: String, vararg rows: String): UsageHead {
        val log = Files.writeString(tmp.resolve("$key-perf.jsonl"), rows.joinToString("\n", postfix = "\n"))
        return UsageHead(
            key = key,
            label = key,
            usage = HeadUsageSource { UsageView(0, 0, null) },
            warn = UsageHeadWarn(warnPct = 0, warnTokens5h = 0),
            sinks = UsageHeadSinks(perf = PerfStatsSource(PerfStats(log))),
            statusline = UsageHeadStatusline(catalog = catalog),
        )
    }

    private suspend fun ApplicationTestBuilder.lineOf(head: String): String {
        val tick = """{"session_id":"a6b15bd7-dead-beef","model":{"id":"grok-4.6"}}"""
        return client.post("/statusline/$head") { setBody(tick) }.bodyAsText()
            .replace(Regex("\u001B\\[[0-9;]*m"), "")
    }

    @Test
    fun `a row the log lost marks the session's figure as short`() = testApplication {
        val heads = listOf(headOver("whole", PRICED_ROW), headOver("torn", PRICED_ROW, TORN_ROW))
        val config = ConfigService(StatePaths(baseOverride = tmp.resolve("state")))
        val route = StatuslineRoute(UsageHeadLookup { name -> heads.filter { it.key == name } }, config)
        routing { post("/statusline/{head}") { route.statusline(call) } }

        val whole = lineOf("whole")
        assertTrue("$2.00" in whole && "≥" !in whole && "⚠" !in whole, "a log read whole needs no mark: $whole")
        val torn = lineOf("torn")
        assertTrue(Regex("≥\\$2\\.00 ⚠[1-9]").containsMatchIn(torn), "the figure is at least this: $torn")
    }
}
