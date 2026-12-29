// A session at its plan's limit still reads At limit after the daemon restarts: the ending is seeded from the tail of
// the head's own perf rows, which the restart left on disk, so the page does not turn into Idle until the session sends
// again, on the head it was turned away from. The restart here is a PerfStats built over a file that an earlier
// daemon wrote; the listing is the real /api/sessions over HTTP.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.core.topology.LaunchDoor
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.head.perf.PerfStats
import splice.head.perf.SessionTotals
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.model.ClientWindows
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import splice.usage.sources.PerfStatsSource
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path

private const val LIMITED = "a1a1a1a1-0000-4000-8000-000000000001"
private const val LIMIT_CLEARED = "b2b2b2b2-0000-4000-8000-000000000002"
private const val WENT_THROUGH = "c3c3c3c3-0000-4000-8000-000000000003"
private val DOOR = LaunchDoor("claude", "http://127.0.0.1:3096/door", machine = null)
private const val NOW_MS = 1_791_690_000_000L
private const val HOUR_S = 3_600L
private const val WAIT_MS = 30_000L
private const val POLL_MS = 20L

class SessionLimitSurvivesRestartTest {
    @TempDir
    lateinit var tmp: Path

    private val windows = ClientWindows()

    private fun row(
        session: String,
        outcome: String,
        ts: Long,
        resetEpochSeconds: Long? = null,
        retries: Int = 0,
    ): String = buildString {
        append("""{"ts":$ts,"model":"gpt-5.6-sol","outcome":"$outcome","compact":false,""")
        append(""""session":"${session.take(8)}",""")
        append(""""account":"Torad"""")
        resetEpochSeconds?.let { append(""","earliest_reset_epoch_seconds":$it""") }
        if (retries > 0) append(""","retries":$retries""")
        append("}")
    }

    /** The listing over [rowsBeforeRestart]: the sessions run on the head, or with [onDoor] on the gateway's door in a
     *  daemon with no heads, where the rows are its provider's. */
    private fun listing(
        rowsBeforeRestart: List<String>,
        onDoor: Boolean = false,
        totals: SessionTotals? = null,
    ): Map<String, JsonObject> {
        val perf = tmp.resolve("claudex-perf.jsonl")
        Files.writeString(perf, rowsBeforeRestart.joinToString("\n", postfix = "\n"))
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        listOf(LIMITED, LIMIT_CLEARED, WENT_THROUGH).forEachIndexed { at, id ->
            val row = """{"pid":${at + 1},"sessionId":"$id","updatedAt":$NOW_MS,"version":"2.1.289"}"""
            Files.writeString(sessions.resolve("${at + 1}.json"), row)
        }
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        // the restart: a fresh PerfStats over the file the earlier daemon left, with nothing noted in memory
        val books = mapOf("claudex" to managed(PerfStatsSource(PerfStats(perf, totals = totals))))
        val control = controlServerFor(
            port = 0,
            heads = if (onDoor) emptyMap() else books,
            config = ConfigService(paths),
            runtime = ControlRuntime(
                sessions = SessionRegistry(
                    sessionsDir = sessions,
                    routeOf = { if (onDoor) SessionRoute.Door(DOOR) else SessionRoute.Head("claudex") },
                    pidAlive = { true },
                    clock = { NOW_MS },
                ),
            ),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        if (onDoor) control.fixture.gatewayBooks = providerBooks(books)
        runBlocking { control.start() }
        val client = HttpClient(CIO)
        try {
            return runBlocking {
                withTimeout(WAIT_MS) {
                    while (runCatching { Socket("127.0.0.1", control.listeningPort).close() }.isFailure) {
                        delay(POLL_MS)
                    }
                    val body = client.get("http://127.0.0.1:${control.listeningPort}/api/sessions") {
                        header("Authorization", "Bearer ${mgmt.get()}")
                    }.bodyAsText()
                    Json.parseToJsonElement(body).jsonObject.getValue("sessions").jsonArray
                        .map { it.jsonObject }
                        .associateBy { it.getValue("session_id").jsonPrimitive.content }
                }
            }
        } finally {
            client.close()
            control.stop()
        }
    }

    @Test
    fun `a session whose last turn ended at its limit reads At limit with its reset time after a restart`() {
        val now = System.currentTimeMillis()
        val resetS = now / 1_000 + HOUR_S
        val listed = listing(
            listOf(
                row(LIMITED, "ok", now - 120_000),
                row(LIMITED, "error:plan-limit", now - 60_000, resetS),
                row(LIMIT_CLEARED, "error:plan-limit", now - 90_000, now / 1_000 - 30),
                row(WENT_THROUGH, "error:plan-limit", now - 90_000, resetS),
                row(WENT_THROUGH, "ok", now - 30_000),
            ),
        )

        val ended = listed.getValue(LIMITED).getValue("ended_by").jsonObject
        assertEquals("error:plan-limit", ended.getValue("outcome").jsonPrimitive.content)
        assertEquals("Torad", ended.getValue("account").jsonPrimitive.content)
        assertEquals(resetS * 1_000, ended.getValue("reset_ms").jsonPrimitive.longOrNull)
        assertNull(listed.getValue(LIMIT_CLEARED)["ended_by"], "a window whose reset has passed is not At limit")
        assertNull(listed.getValue(WENT_THROUGH)["ended_by"], "a request that went through after the limit clears it")
    }

    @Test
    fun `a session whose last turn splice re-sent until it gave up says how it ended and how many times`() {
        val now = System.currentTimeMillis()
        val listed = listing(
            listOf(
                row(LIMITED, "error:upstream-failed", now - 60_000, retries = 3),
                row(LIMIT_CLEARED, "error:turn-cap", now - 60_000, retries = 1),
                row(WENT_THROUGH, "error:upstream-failed", now - 90_000, retries = 3),
                row(WENT_THROUGH, "ok", now - 30_000, retries = 2),
            ),
        )

        val gaveUp = listed.getValue(LIMITED).getValue("ended_by").jsonObject
        assertEquals("error:upstream-failed", gaveUp.getValue("outcome").jsonPrimitive.content)
        assertEquals(3L, gaveUp.getValue("retries").jsonPrimitive.longOrNull)
        val capped = listed.getValue(LIMIT_CLEARED).getValue("ended_by").jsonObject
        val read = listOf("outcome", "retries").map { capped.getValue(it).jsonPrimitive.content }
        assertEquals(listOf("error:turn-cap", "1"), read)
        assertNull(listed.getValue(WENT_THROUGH)["ended_by"], "a request that went through after it clears it")
    }

    @Test
    fun `a door session says its login, turns, served model and window with no head configured`() {
        val now = System.currentTimeMillis()
        val totals = SessionTotals(tmp.resolve("claudex-session-totals.json"), TurnPrice(null))
        val spent = mapOf(PerfKeys.IN_TOKENS to 100L, PerfKeys.OUT_TOKENS to 10L)
        repeat(2) { totals.add(LIMITED.take(8), "gpt-5.6-sol", spent, now - 60_000) }
        windows.record(LIMITED, 272_000)
        try {
            val listed = listing(listOf(row(LIMITED, "ok", now - 60_000)), onDoor = true, totals = totals)

            val read = listOf("head", "account", "account_provider", "turns", "served_model", "client_context_window")
                .map { listed.getValue(LIMITED).getValue(it).jsonPrimitive.content }
            assertEquals(listOf("door", "primary", "claudex", "2", "gpt-5.6-sol", "272000"), read)
            assertNull(listed.getValue(WENT_THROUGH)["account_provider"], "the gateway served it nothing")
        } finally {
            totals.flushNow()
        }
    }

    @Test
    fun `a door session at its provider's limit reads At limit with no head configured`() {
        val now = System.currentTimeMillis()
        val resetS = now / 1_000 + HOUR_S
        val listed = listing(listOf(row(LIMITED, "error:plan-limit", now - 60_000, resetS)), onDoor = true)

        val ended = listed.getValue(LIMITED).getValue("ended_by").jsonObject
        assertEquals("error:plan-limit", ended.getValue("outcome").jsonPrimitive.content)
        assertEquals(resetS * 1_000, ended.getValue("reset_ms").jsonPrimitive.longOrNull)
    }

    private fun managed(perf: PerfStatsSource): ManagedHead = ManagedHead(
        head = object : Head {
            override val key = "claudex"
            override val label = "Claudex"
            override val port = 0
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun healthSnapshot() = HeadHealth(true, true, 0, "claudex")
        },
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(true, "claudex", emptyMap())
        },
        sources = HeadSources(
            usage = HeadUsageSource { UsageView(0, 0, null) },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int) = ""
                override fun path() = ""
            },
            perf = perf,
        ),
        usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
        authSurface = HeadAuthSurface(authKind = "chatgpt-oauth"),
        statusline = StatuslineContext(clientWindows = windows),
    )
}
