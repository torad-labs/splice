// A turn in which splice answers a tool is several requests to its provider (docs/specs/harness.md, decision 15). Its
// head asks the listener between them whether it may go on, with what the turn has billed so far, and is told why it
// ends once that has spent a budget that blocks or reached the tokens its person may use in a minute; its one row
// says how many rounds it was, the calls splice answered, their time and the limit that ended it. Over real HTTP on
// loopback, in front of a head that plays a turn of two rounds, on a clock the test moves.
package splice.server

import com.sun.net.httpserver.HttpServer
import io.ktor.http.Parameters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.server.ServedSpend
import splice.core.server.ServedTokens
import splice.core.server.ServedTurn
import splice.core.server.TurnLoop
import splice.core.server.TurnPace
import splice.core.topology.ServerConfig
import splice.core.topology.ServerLimits
import splice.core.topology.ServerTeams
import splice.core.turn.SERVED_TURN_HEADER
import splice.server.profile.ServerMode
import splice.server.routes.ServerAnswer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

internal class ServerTurnRoundsTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val clock = SetClock()
    private val rig = ServerRig(clock = clock)

    /** What the listener answered the head after each round of the turn it plays: null while the turn may go on. */
    private val told = CopyOnWriteArrayList<String>()

    /** How long the second round's tools took, which the head waits out before it asks again. */
    @Volatile
    private var toolSeconds = 0L

    private val head = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/messages") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            // As a head does: it asks after each round that ends on calls splice answers, then says how the turn went.
            val id = exchange.requestHeaders.getFirst(SERVED_TURN_HEADER).orEmpty()
            told += rig.board.ends(id, AFTER_ONE)?.why.orEmpty()
            clock.pass(toolSeconds)
            val end = rig.board.ends(id, AFTER_TWO)
            told += end?.why.orEmpty()
            rig.board.ended(id, ENDED.copy(loop = ENDED.loop.copy(endedBy = end?.limit)))
            val answer = """{"type":"message","content":[{"type":"text","text":"from the box"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        start()
    }

    private fun serve(config: ServerConfig = rig.config): ServerMode =
        rig.open(state, listOf(StandInHead(head.address.port)), config)

    @AfterEach
    fun stop() {
        rig.close()
        head.stop(0)
    }

    private fun turn(key: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/claude-team/v1/messages"))
            .header("Content-Type", "application/json")
            .header("x-api-key", key)
            .POST(HttpRequest.BodyPublishers.ofString(TURN_BODY))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun budget(mode: ServerMode, name: String, action: String, scope: String = "person") {
        val asked = buildJsonObject {
            put("scope", scope)
            put("name", name)
            put("daily_usd", 1.0)
            put("action", action)
        }
        assertInstanceOf(ServerAnswer.Done::class.java, runBlocking { mode.books.budgetApi.set(asked) })
    }

    /** The rows [person] has in the ledger, once there are [count] of them. A second passes first: the ledger is read
     *  up to now, and a row written this instant is not before it. */
    private fun rows(mode: ServerMode, person: String, count: Int): List<JsonObject> {
        clock.pass(1)
        val asked = Parameters.build { append("person", person) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WITHIN_S)
        while (true) {
            val answer = runBlocking { mode.books.usageApi.rows(asked) }
            val rows = assertInstanceOf(ServerAnswer.Done::class.java, answer).body.getValue("rows").jsonArray
            if (rows.size >= count) return rows.map { it.jsonObject }
            check(System.nanoTime() < deadline) { "$person never had $count rows: $rows" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(POLL_MS))
        }
    }

    /** What [row] says under each of [names], in their order. */
    private fun said(row: JsonObject, vararg names: String): List<String> =
        names.map { row.getValue(it).jsonPrimitive.content }

    @Test
    fun `a budget that blocks ends a turn between its rounds once the turn's own bill has spent it`() {
        val mode = serve()
        budget(mode, "ada@team.example", "block")

        assertEquals(200, turn(rig.keyFor("ada@team.example")).statusCode())

        // 0.40 USD after one round is within the 1.00 a day; 1.20 after two is not, though no row holds the turn yet.
        assertEquals("", told[0])
        assertEquals(
            "the daily budget of ada@team.example is spent: 1.2 of 1 USD at the models' rate cards; ask the " +
                "server's operator to raise it, or wait for the next day",
            told[1],
        )
    }

    @Test
    fun `a budget that warns ends no turn, and neither does another person's`() {
        val mode = serve()
        budget(mode, "ada@team.example", "warn")
        budget(mode, "bob@team.example", "block")

        assertEquals(200, turn(rig.keyFor("ada@team.example")).statusCode())
        assertEquals(200, turn(rig.keyFor("cy@team.example")).statusCode())

        assertEquals(listOf("", "", "", ""), told.toList())
    }

    @Test
    fun `the tokens a person may use in a minute end a turn whose rounds reach them within it`() {
        serve(rig.config.copy(limits = ServerLimits(tpmPerPerson = CAP)))

        assertEquals(200, turn(rig.keyFor("ada@team.example")).statusCode())

        assertEquals("", told[0])
        assertTrue(
            told[1].startsWith("ada@team.example's turns used 2460 tokens in the last minute, this one among them"),
            told[1],
        )
        assertTrue("tpm_per_person = $CAP" in told[1], told[1])
    }

    @Test
    fun `a round whose tools took longer than a minute leaves the minute its first round was in`() {
        serve(rig.config.copy(limits = ServerLimits(tpmPerPerson = CAP)))
        toolSeconds = OVER_A_MINUTE_S

        assertEquals(200, turn(rig.keyFor("ada@team.example")).statusCode())

        assertEquals(listOf("", ""), told.toList())
    }

    @Test
    fun `a turn's row says its rounds, the calls splice answered in it and their time`() {
        val mode = serve()

        assertEquals(200, turn(rig.keyFor("ada@team.example")).statusCode())

        val row = rows(mode, "ada@team.example", 1).single()
        assertEquals(listOf("2", "1", "640"), said(row, "rounds", "tool_calls", "tool_ms"))
        assertEquals(listOf("2400", "60"), said(row, "prompt_tokens", "completion_tokens"))
        assertEquals(JsonNull, row["ended_by_limit"], "no limit ended it")
    }

    @Test
    fun `a turn's row names the limit that ended it, and is still an answered request`() {
        val teams = ServerTeams(byDomain = mapOf("team.example" to "core"))
        val mode = serve(rig.config.copy(teams = teams))
        budget(mode, "ada@team.example", "block")
        budget(mode, "core", "block", scope = "team")
        runBlocking {
            val capped = buildJsonObject { put("tpm", CAP) }
            assertInstanceOf(ServerAnswer.Done::class.java, mode.personApi.set("cy@elsewhere.example", capped))
        }

        for ((person, limit) in LIMITS) {
            assertEquals(200, turn(rig.keyFor(person)).statusCode())
            val row = rows(mode, person, 1).single()
            assertEquals(listOf("200", "ok", limit), said(row, "status", "outcome", "ended_by_limit"))
        }
        // A report counts them apart from errors, which they are not.
        val report = runBlocking { mode.books.usageApi.report(Parameters.build { append("by", "team") }) }
        val core = assertInstanceOf(ServerAnswer.Done::class.java, report).body.getValue("groups").jsonArray
            .map { it.jsonObject }.single { it.getValue("key").jsonPrimitive.content == "core" }
        assertEquals(listOf("2", "0", "2"), said(core, "requests", "errors", "ended_by_limit"))
    }

    @Test
    fun `a request refused before any provider says no round, and a row written before rounds were kept reads`() {
        // One line as the ledger wrote it before a row said its rounds.
        Files.createDirectories(state.resolve("server"))
        Files.writeString(state.resolve("server").resolve("ledger.jsonl"), OLD_ROW + "\n")
        val mode = serve(rig.config.copy(limits = ServerLimits(inflightPerPerson = 1, rpmPerPerson = 1)))
        val eve = rig.keyFor("eve@team.example")
        assertEquals(200, turn(eve).statusCode())
        assertEquals(429, turn(eve).statusCode())

        val refused = rows(mode, "eve@team.example", 2).last()
        assertEquals(listOf("refused", "0", "0", "0"), said(refused, "outcome", "rounds", "tool_calls", "tool_ms"))

        val old = rows(mode, "old@team.example", 1).single()
        assertEquals(listOf("1200"), said(old, "prompt_tokens"))
        val later = listOf("rounds", "tool_calls", "tool_ms", "ended_by_limit")
        assertEquals(later.map { JsonNull }, later.map(old::get))
        assertNull(told.firstOrNull { it.isNotEmpty() }, "nothing held eve to a budget or a token cap")
    }
}

// Two rounds of 1230 tokens reach it; one does not.
private const val CAP = 2_000

/** Whose limit ends each person's turn: one over their own budget, one over their team's, one at their token cap. */
private val LIMITS = mapOf(
    "ada@team.example" to "person_budget",
    "bob@team.example" to "team_budget",
    "cy@elsewhere.example" to "tokens_per_minute",
)
private const val OVER_A_MINUTE_S = 61L
private const val WITHIN_S = 20L
private const val POLL_MS = 20L

/** What the turn has billed once its first round ended, and once its second did. */
private val AFTER_ONE = ServedSpend(ServedTokens(prompt = 1_200, cached = 0, completion = 30), costUsd = 0.4)
private val AFTER_TWO = ServedSpend(ServedTokens(prompt = 2_400, cached = 1_200, completion = 60), costUsd = 1.2)

private val ENDED = ServedTurn(
    model = "team-model",
    upstream = null,
    outcome = "ok",
    tokens = AFTER_TWO.tokens,
    costUsd = null,
    pace = TurnPace(ttftMs = 12),
    speed = null,
    loop = TurnLoop(rounds = 2, toolCalls = 1, toolMs = 640),
)

private const val TURN_BODY = """{"model":"team-model","max_tokens":8,"messages":[{"role":"user","content":"hi"}]}"""

private const val OLD_ROW =
    """{"at":"2026-11-14T14:00:00Z","person":"old@team.example","team":null,"device":"spk_old","command":""" +
        """"claude-team","model":"team-model","route":"messages","upstream":null,"status":200,"outcome":"ok",""" +
        """"prompt_tokens":1200,"cached_tokens":200,"completion_tokens":30,"ttft_ms":12,"duration_ms":900,""" +
        """"prefill_tps":null,"decode_tps":null,"cost_usd":null}"""
