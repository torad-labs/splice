// NEW: Dec 24, 2026 — Settings > Your data reaches the totals of the providers the gateway serves. The history save and
// the delete walked the heads alone, so on an install with no heads a shorter window trimmed no session's cost, and a
// delete took the files while the running daemon still held them and wrote them back at its next flush.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.head.perf.PerfStats
import splice.head.perf.SessionTotals
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import splice.usage.sources.PerfStatsSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.days

private const val PROVIDER = "codex"
private const val OLD = "a1a1a1a1"
private const val RECENT = "b2b2b2b2"
private val SPENT = mapOf(PerfKeys.IN_TOKENS to 100L, PerfKeys.OUT_TOKENS to 10L)

class GatewayHistoryRoutesTest {
    @TempDir
    lateinit var tmp: Path

    private val paths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }

    /** The provider's live totals: one session last active ten days ago and one now, already on disk. */
    private val totals by lazy {
        val now = System.currentTimeMillis()
        SessionTotals(paths.sessionTotalsFile(PROVIDER), TurnPrice(null)).also {
            it.add(OLD, "gpt-5.6-sol", SPENT, now - 10.days.inWholeMilliseconds)
            it.add(RECENT, "gpt-5.6-sol", SPENT, now)
            it.flushNow()
        }
    }

    private fun books() = GatewayBooks(
        provider = PROVIDER,
        key = PROVIDER,
        sources = HeadSources(
            usage = HeadUsageSource { UsageView(0, 0, null) },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int) = ""
                override fun path() = ""
            },
            perf = PerfStatsSource(PerfStats(paths.perfStatsFile(PROVIDER), totals = totals)),
        ),
        usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
        billing = GatewayBilling("api-key", family = null),
    )

    /** A daemon with no heads, whose gateway serves the one provider; [act] calls its routes with the console's key. */
    private fun serving(act: suspend (HttpClient, base: String, key: String) -> Unit) {
        val mgmt = MgmtKey(paths)
        val served = listOf(books())
        val control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        control.fixture.gatewayBooks = GatewayBooksSource { served }
        control.fixture.turnStatistics = paths
        val client = HttpClient(CIO)
        try {
            runBlocking {
                control.start()
                act(client, "http://127.0.0.1:${control.listeningPort}", mgmt.get())
            }
        } finally {
            client.close()
            control.stop()
            totals.flushNow()
        }
    }

    @Test
    fun `a shorter window drops a gateway provider's session totals from before it`() = serving { client, base, key ->
        val read = client.get("$base/api/history?days=1") { header("Authorization", "Bearer $key") }.bodyAsText()
        val cut = Json.parseToJsonElement(read).jsonObject.getValue("cut").jsonObject
            .getValue("cutoff_epoch_ms").jsonPrimitive.content

        val saved = client.put("$base/api/history") {
            header("Authorization", "Bearer $key")
            setBody("""{"days":"1","delete_before_epoch_ms":$cut}""")
        }

        assertEquals(200, saved.status.value, saved.bodyAsText())
        assertNull(totals.totalFor(OLD), "a session last active before the cut keeps no cost")
        assertNotNull(totals.totalFor(RECENT), "a session still working inside the window keeps its cost")
    }

    @Test
    fun `deleting kept turns clears a gateway provider's totals, and its next flush writes none back`() =
        serving { client, base, key ->
            val file = paths.sessionTotalsFile(PROVIDER)
            assertTrue(Files.exists(file), "the totals are on disk before the delete")

            val reply = client.delete("$base/api/kept/turns") { header("Authorization", "Bearer $key") }
            totals.flushNow()

            assertEquals(200, reply.status.value, reply.bodyAsText())
            assertNull(totals.totalFor(RECENT), "the running daemon holds no total")
            assertFalse(Files.exists(file), "nothing the daemon still held was written back")
        }

    @Test
    fun `following a deletion receipt twice preserves sessions created after the deletion`() =
        serving { client, base, key ->
            val accepted = client.delete("$base/api/kept/turns") {
                header("Authorization", "Bearer $key")
                header("Prefer", "respond-async")
            }
            assertEquals(202, accepted.status.value)
            val progress = Json.parseToJsonElement(accepted.bodyAsText()).jsonObject.getValue("progress")
                .jsonPrimitive.content
            val done = client.get("$base$progress") { header("Authorization", "Bearer $key") }
            assertEquals(200, done.status.value)
            assertNull(totals.totalFor(RECENT))
            totals.add(RECENT, "gpt-5.6-sol", SPENT, System.currentTimeMillis())
            totals.flushNow()
            val followed = client.get("$base$progress") { header("Authorization", "Bearer $key") }
            assertEquals(200, followed.status.value)
            assertNotNull(totals.totalFor(RECENT), "following the old receipt must never clear new session totals")
            assertTrue(Files.exists(paths.sessionTotalsFile(PROVIDER)))
        }
}
