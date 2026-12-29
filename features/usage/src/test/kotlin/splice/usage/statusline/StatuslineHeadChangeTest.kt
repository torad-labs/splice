// NEW: Dec 29, 2026 — a tick of the status line reads the head as it is now. A head taken down and brought back under the
// same key and label has a new account pool, new turns and new client windows, and the line kept reading the old ones.
package splice.usage.statusline

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.pool.HeadAccountPoolSource
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountView
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelRates
import splice.core.perf.PerfSessionTail
import splice.core.perf.PerfSessionTurn
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.storage.model.ClientWindows
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadStatusline
import splice.usage.UsageHeadWarn
import splice.usage.perf.HeadPerfSource
import splice.usage.perf.HeadSessionPerfSource
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Path

private const val SESSION = "7d1f0c55-2b1a-4d0e-8f4e-209209209209"
private const val MODEL = "grok-4.6"
private val COLOURS = Regex("\u001B\\[[0-9;]*m")

/** One turn of [inTokens] fresh input, on [MODEL]. */
private class OneTurn(private val inTokens: Long) : HeadPerfSource, HeadSessionPerfSource {
    override fun tailNumeric(n: Int): List<Map<String, Long>> = emptyList()

    override fun sessionTail(sessionId: String): PerfSessionTail {
        val counters = mapOf(
            "in_tokens" to inTokens,
            "cached_tokens" to 0L,
            "cache_write_tokens" to 0L,
            "out_tokens" to 0L,
        )
        return PerfSessionTail(listOf(PerfSessionTurn(MODEL, counters)), null)
    }
}

class StatuslineHeadChangeTest {
    @TempDir
    lateinit var tmp: Path

    private val catalog = ModelCatalog(
        discoveryPrefix = "claude-grok--",
        models = listOf(
            ModelEntry(
                id = MODEL,
                label = "Grok 4.6",
                contextWindow = 256_000,
                rates = ModelRates(input = 1.0, cacheRead = 1.0, output = 1.0),
            ),
        ),
        defaultContextWindow = 256_000,
        pinnedModel = MODEL,
    )

    private fun head(account: String, turn: OneTurn, windows: ClientWindows) = UsageHead(
        key = "grok",
        label = "grok",
        usage = HeadUsageSource { UsageView(0, 0, null) },
        warn = UsageHeadWarn(warnPct = 0, warnTokens5h = 0),
        sinks = UsageHeadSinks(
            perf = turn,
            accountPool = HeadAccountPoolSource {
                val accounts = listOf(
                    HeadAccountView("primary", true, false, true, "pro"),
                    HeadAccountView(account, false, true, true, "pro"),
                )
                HeadAccountPoolView(selectedLabel = account, accounts = accounts, lastSwitch = null)
            },
        ),
        statusline = UsageHeadStatusline(catalog = catalog, clientWindows = windows),
    )

    private fun ApplicationTestBuilder.serve(heads: UsageHeadLookup) {
        val route = StatuslineRoute(heads, ConfigService(StatePaths(baseOverride = tmp.resolve("state"))))
        application { routing { post("/statusline/{head}") { route.statusline(call) } } }
    }

    private suspend fun ApplicationTestBuilder.line(body: String): String {
        val reply = client.post("/statusline/grok") { setBody(body) }
        assertEquals(HttpStatusCode.OK, reply.status)
        return reply.bodyAsText().replace(COLOURS, "")
    }

    @Test
    fun `a head brought back under its own key is read for its account, its spend and its windows`() =
        testApplication {
            var now = head("work", OneTurn(2_000_000L), ClientWindows())
            serve { listOf(now) }
            val tick = """{"session_id":"$SESSION","model":{"id":"$MODEL"},"cost":{"total_cost_usd":9.99},
                "context_window":{"context_window_size":400000}}"""
            val before = line(tick)
            assertTrue("work" in before && "$2.00" in before, before)

            val windows = ClientWindows()
            now = head("home", OneTurn(5_000_000L), windows)
            val after = line(tick)
            assertTrue("home" in after && "work" !in after, "the account in use now: $after")
            assertTrue("$5.00" in after, "the spend its own turns record: $after")
            assertEquals(400_000L, windows.windowFor(SESSION), "the head in use learns the session's window")

            now = now.copy(anthropicUpstream = true)
            assertTrue("$9.99" in line(tick), "Claude Code's own figure once the upstream is Anthropic")
        }

    @Test
    fun `a reset time no calendar holds leaves out the time and keeps the line`() = testApplication {
        serve { listOf(head("work", OneTurn(0L), ClientWindows())) }

        val drawn = line(
            """{"model":{"id":"$MODEL"},"rate_limits":{
                "five_hour":{"used_percentage":60,"resets_at":${Long.MAX_VALUE}},
                "seven_day":{"used_percentage":72,"resets_at":4102444800}}}""",
        )

        assertTrue("5h █████░░░ 60%" in drawn && "7d ██████░░ 72%→" in drawn, drawn)
        assertFalse("60%→" in drawn, "no time is made up for it: $drawn")
        assertTrue("Grok 4.6" in drawn && "work" in drawn, "the rest of the line still draws: $drawn")
    }
}
