// usage-gateway-turns (Nov 30, 2026): one real daemon, every turn through the door. A provider that two legacy heads
// still name (their keys are not the provider's), a provider with no head, and a provider no turn reaches. The usage
// readers read per provider: each provider's turns under its own row, once, an untouched provider a row of zeros, and
// no head's key at all, heads being unsupported. Before this, /api/perf/summary and /api/economics listed only the
// heads, at zero, on a machine that had run gateway sessions all day, and no row for a provider with no head.
// Budgets are by provider the same way: a cap on a provider refuses its turns, and one left on a head's name says it caps
// nothing rather than reading as unspent.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

class GatewayTurnsUsageDaemonTest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val controlPort = TestPorts.reserve()
    private val acme = FormatProvider(Format.CHAT, "acme-1", "acme-ok")
    private val solo = FormatProvider(Format.CHAT, "solo-1", "solo-ok")
    private val idle = FormatProvider(Format.CHAT, "idle-1", "idle-ok")

    @TempDir
    lateinit var tmp: Path

    private val statePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    private val terminal by lazy { FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }

    @Test
    fun `the usage readers count each provider's turns once, per provider, with no head rows`() = runBlocking {
        try {
            running {
                repeat(ACME_TURNS) { turn("claude-acme--acme-1", "acme-ok") }
                repeat(SOLO_TURNS) { turn("claude-solo--solo-1", "solo-ok") }

                // Each turn's row is written after its answer, so either provider's can be the last to land.
                val written = { rows: Rows ->
                    rows.count("acme") == ACME_TURNS.toLong() && rows.count("solo") == SOLO_TURNS.toLong()
                }
                val summary = awaitRows("/api/perf/summary?window=24h", written)
                assertEquals(SOLO_TURNS.toLong(), summary.count("solo"), "a provider with no head: $summary")
                assertEquals(ACME_TURNS.toLong(), summary.count("acme"), "two heads on one provider: $summary")
                assertEquals(PROVIDERS, summary.keys, "one row per provider and none per head: $summary")
                assertEquals(0L, summary.count("idle"), "a provider no turn reached reads zero, not missing")
                assertEquals((ACME_TURNS + SOLO_TURNS).toLong(), summary.values.sum(), "every turn counted once")
                assertEquals("solo", summary.provider("solo"), "the row says its provider")

                val economics = awaitRows("/api/economics", written)
                assertEquals(ACME_TURNS.toLong(), economics.count("acme"), "economics: $economics")
                assertEquals(SOLO_TURNS.toLong(), economics.count("solo"), "economics: $economics")
                assertEquals(0L, economics.count("idle"), "economics reads the untouched provider at zero")
                assertEquals(PROVIDERS, economics.keys, "economics: $economics")
                assertEquals((ACME_TURNS + SOLO_TURNS).toLong(), economics.values.sum(), "economics counts once")

                // the meter's 5h window keeps one entry per minute, not per turn: each served provider has output in it
                val usage = rows("/api/usage")
                assertTrue(usage.count("solo") > 0 && usage.count("acme") > 0, "usage: $usage")
                assertEquals(0L, usage.count("idle"), "usage: $usage")
                assertEquals(PROVIDERS, usage.keys, "usage: $usage")
                assertEquals("acme", usage.provider("acme"), "the row says its provider")

                val turns = get("/api/perf/turns?head=solo&since=0")
                assertEquals(200, turns.first, turns.second)
                val listed = json.parseToJsonElement(turns.second).jsonObject.getValue("heads").jsonArray
                assertEquals(listOf("solo"), listed.map { it.jsonObject.getValue("key").jsonPrimitive.content })

                val live = get("/api/heads/solo/turns/live")
                assertEquals(200, live.first, "a provider's live turns are read by its key: ${live.second}")
            }
        } finally {
            listOf(acme, solo, idle).forEach(FormatProvider::stop)
            client.close()
        }
    }

    @Test
    fun `a budget caps the provider it names, and one naming a head is said to cap nothing`() = runBlocking {
        try {
            // budgets.json as a 0.6.4 console left it, beside one on a provider: both block at no spend at all
            Files.createDirectories(statePaths.stateDir)
            Files.writeString(
                statePaths.stateDir.resolve("budgets.json"),
                """{"budgets":[{"head":"claude-acme","daily_usd":0.0,"action":"block"},""" +
                    """{"head":"solo","daily_usd":0.0,"action":"block"}]}""",
            )
            running {
                val read = json.parseToJsonElement(get("/api/budgets").second).jsonObject
                assertEquals(
                    PROVIDERS,
                    read.getValue("providers").jsonArray.map { it.jsonPrimitive.content }.toSet(),
                    "the names a budget may take: $read",
                )
                val rows = read.getValue("budgets").jsonArray.associateBy { it.jsonObject.str("head") }
                val stale = rows.getValue("claude-acme").jsonObject
                assertEquals("false", stale.str("applies"), "a head's budget caps nothing: $stale")
                assertTrue(stale.str("not_applied").orEmpty().contains("caps nothing"), "and says so: $stale")
                assertEquals("true", rows.getValue("solo").jsonObject.str("applies"), "a provider's budget applies")

                val before = solo.turns.size
                val refused = post("claude-solo--solo-1")
                assertTrue(refused.first != 200, "the provider's block budget refuses its turn: ${refused.second}")
                assertTrue("reached its daily budget" in refused.second, "and it is the budget: ${refused.second}")
                assertEquals(before, solo.turns.size, "a refused turn never reaches the provider")
                turn("claude-acme--acme-1", "acme-ok")

                val put = put("""{"budgets":[{"head":"acme-fast","daily_usd":1.0,"action":"warn"}]}""")
                assertEquals(400, put.first, "a budget naming no provider is refused: ${put.second}")
                assertTrue("acme" in put.second && "solo" in put.second, "naming the providers: ${put.second}")

                val lifted = put("""{"budgets":[]}""")
                assertEquals(200, lifted.first, lifted.second)
                turn("claude-solo--solo-1", "solo-ok")
            }
        } finally {
            listOf(acme, solo, idle).forEach(FormatProvider::stop)
            client.close()
        }
    }

    @Test
    fun `a typo in one budget leaves the block cap beside it refusing its turns`() = runBlocking {
        try {
            Files.createDirectories(statePaths.stateDir)
            Files.writeString(
                statePaths.stateDir.resolve("budgets.json"),
                """{"budgets":[{"head":"acme","daily_usd":0.0,"action":"blok"},""" +
                    """{"head":"solo","daily_usd":0.0,"action":"block"}]}""",
            )
            running {
                val before = solo.turns.size
                val refused = post("claude-solo--solo-1")
                assertTrue(refused.first != 200, "the correct block budget refuses its turn: ${refused.second}")
                assertEquals(before, solo.turns.size, "a refused turn never reaches the provider")
                turn("claude-acme--acme-1", "acme-ok")
            }
        } finally {
            listOf(acme, solo, idle).forEach(FormatProvider::stop)
            client.close()
        }
    }

    /** Each row of a route's `heads`, by key: its turn count, and the provider it says. */
    private class Rows(val counts: Map<String, Long?>, val providers: Map<String, String?>) {
        val values: Collection<Long> get() = counts.values.map { it ?: 0L }

        val keys: Set<String> get() = counts.keys

        /** The row's count, failing when the row is missing: zero must be said, never left out. */
        fun count(key: String): Long {
            require(key in counts) { "no row $key: $counts" }
            return counts[key] ?: 0L
        }

        fun provider(key: String): String? = providers[key]

        override fun toString(): String = counts.toString()
    }

    private suspend fun awaitRows(path: String, ready: (Rows) -> Boolean): Rows = withTimeout(20_000) {
        var read = rows(path)
        while (!ready(read)) {
            delay(100.milliseconds)
            read = rows(path)
        }
        read
    }

    private suspend fun rows(path: String): Rows {
        val (status, body) = get(path)
        assertEquals(200, status, "$path: $body")
        val heads = json.parseToJsonElement(body).jsonObject.getValue("heads").jsonArray.map { it.jsonObject }
        // Two rows of one key would fold into one below, and an idle provider's second row changes no total.
        assertEquals(heads.map { it.str("key") }.distinct(), heads.map { it.str("key") }, "$path: one row per key")
        return Rows(
            heads.associate { row -> row.str("key")!! to countOf(row) },
            heads.associate { row -> row.str("key")!! to row.str("provider") },
        )
    }

    /** The turns a row counts, as each route says it: the summary's `count`, the hours' `turns`, the meter's
     *  `entries`, which are its minutes. */
    private fun countOf(row: JsonObject): Long? = when {
        "count" in row -> row.getValue("count").jsonPrimitive.long
        "buckets" in row -> row.getValue("buckets").jsonArray.sumOf {
            it.jsonObject.getValue("turns").jsonPrimitive.long
        }
        else -> row["usage"]?.jsonObject?.get("entries")?.jsonPrimitive?.long
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

    private suspend fun get(path: String): Pair<Int, String> {
        val response = client.get("http://127.0.0.1:$controlPort$path") {
            header("Authorization", "Bearer ${MgmtKey(statePaths).get()}")
        }
        return response.status.value to response.bodyAsText()
    }

    private suspend fun put(body: String): Pair<Int, String> {
        val response = client.put("http://127.0.0.1:$controlPort/api/budgets") {
            header("Authorization", "Bearer ${MgmtKey(statePaths).get()}")
            header("Content-Type", "application/json")
            setBody(body)
        }
        return response.status.value to response.bodyAsText()
    }

    /** One whole turn named [selector], answered however it is: the status and the body. */
    private suspend fun post(selector: String): Pair<Int, String> {
        val response = client.post("http://127.0.0.1:$controlPort/door/v1/messages") {
            header("Authorization", "Bearer $terminal")
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", "gateway-turns-usage")
            setBody(
                """{"model":"$selector","max_tokens":64,"stream":false,""" +
                    """"messages":[{"role":"user","content":"hello"}]}""",
            )
        }
        return response.status.value to response.bodyAsText()
    }

    private suspend fun turn(selector: String, says: String) {
        val (status, body) = post(selector)
        assertEquals(200, status, "$selector: $body")
        assertTrue(says in body, "$selector: $body")
    }

    private suspend fun running(checks: suspend () -> Unit) {
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml()),
            statePaths = statePaths,
            log = { logged.add(it) },
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        try {
            daemon.start()
            runCatching { awaitListening(controlPort) }
                .getOrElse { throw AssertionError("${it.message}; daemon log:\n${logged.joinToString("")}", it) }
            checks()
        } finally {
            daemon.stop()
        }
    }

    private fun toml(): String = buildString {
        appendLine("[daemon]\ncontrol_port = $controlPort\n")
        appendLine(chatProviderToml(tmp, "acme", acme))
        appendLine(chatProviderToml(tmp, "solo", solo))
        appendLine(chatProviderToml(tmp, "idle", idle))
        appendLine(head("claude-acme"))
        appendLine(head("acme-fast"))
    }

    /** A legacy head on acme, keyed apart from it: its command still launches, through the gateway. */
    private fun head(key: String) = """
        [heads.$key]
        provider = "acme"
        port = ${TestPorts.reserve()}
        discovery_prefix = "legacy-$key--"
        pinned_model = "acme-1"
        claude = { command = "$key" }
    """.trimIndent()
}

private const val ACME_TURNS = 3
private const val SOLO_TURNS = 2
private val PROVIDERS = setOf("acme", "solo", "idle")
