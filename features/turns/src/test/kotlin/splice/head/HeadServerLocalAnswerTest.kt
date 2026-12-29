// NEW (2026-09-05): Claude Code's activity side query is answered by the head itself — through the
// REAL production path (HeadServer over HTTP, both response shapes) — and the upstream never sees it. So is the
// notice a team server hands on in place of a turn (server mode, F9: an out-of-date laptop is told to upgrade).
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.turn.ReasoningDisplay
import splice.core.turn.SERVED_NOTICE_HEADER
import splice.core.turn.ServedNoticeText
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.storage.io.AsyncFileIo
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.transport.UpstreamClient
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class LocalAnswerAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-la", "acct-la")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadServerLocalAnswerTest {

    private val mock = MockChatGptUpstream()
    private val port: Int get() = head.port
    private val lines = CopyOnWriteArrayList<String>()
    private lateinit var head: HeadServer
    private lateinit var perfFile: Path
    private val client = HttpClient(CIO) {
        defaultRequest { bearerAuth("test-inference-token") }
    }

    @BeforeAll
    fun setUp(@TempDir tmp: Path) = runBlocking {
        perfFile = tmp.resolve("perf.jsonl")
        head = HeadServer(
            provider = TestResponsesProvider(
                tuning = ProviderTuning(
                    name = ProviderName(key = "codex", label = "claudex"),
                    catalog = solCatalog(),
                    pinnedModel = "gpt-5.6-sol",
                    auth = LocalAnswerAuth(),
                    locations = ProviderLocations(baseUrl = mock.baseUrl),
                    watchdog = WatchdogBudget(20.seconds, 20.seconds, 30.seconds),
                ),
                reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000),
                log = { lines += it },
            ),
        )
        head.start()
        awaitListening(port)
    }

    @AfterAll
    fun tearDown() = runBlocking {
        head.stop()
        mock.stop()
        client.close()
    }

    // The transcript's last tool call is a Read; the last user message is the side query verbatim.
    private fun body(stream: Boolean) =
        """{"model":"claude-codex--gpt-5.6-sol","stream":$stream,"max_tokens":64,""" +
            """"system":"You are a test.","messages":[{"role":"user","content":"fix it"},""" +
            """{"role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Read",""" +
            """"input":{"file_path":"/repo/src/runAgent.ts"}}]},""" +
            """{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]},""" +
            """{"role":"user","content":"Describe your most recent action in 3-5 words using present tense """ +
            """(-ing). Name the file or function, not the branch. Do not use tools."}]}"""

    private suspend fun post(stream: Boolean, session: String = "sess-label"): String =
        client.post("http://127.0.0.1:$port/v1/messages") {
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", session)
            setBody(body(stream))
        }.bodyAsText()

    @Test
    fun `the streamed side query gets a one-block end_turn answer and upstream sees nothing`() = runBlocking {
        val before = mock.upstreamBodies.size
        val linesBefore = lines.size
        val sse = post(stream = true)
        assertTrue(sse.contains("event: message_start"), sse)
        assertTrue(sse.contains("Reading runAgent.ts"), sse)
        assertTrue(sse.contains("\"stop_reason\":\"end_turn\""), sse)
        assertTrue(sse.contains("event: message_stop"), sse)
        // Wire-exact beyond the text (review of PR 137): the usage block the HUD reads and an id in
        // the shape the client parses (MessageIds), pinned as presence and shape, not values.
        assertTrue(sse.contains("\"usage\":"), "the synthesized answer must carry a usage block: $sse")
        assertTrue(MESSAGE_ID.containsMatchIn(sse), "the message id must match the shape the client parses: $sse")
        assertEquals(before, mock.upstreamBodies.size, "no upstream turn may happen for the side query")
        val said = lines.drop(linesBefore)
        assertEquals(
            1,
            said.count { it.contains("activity label answered locally: \"Reading runAgent.ts\"") },
            said.joinToString(),
        )
    }

    @Test
    fun `an answered side query leaves a perf row that names its kind and counts as no turn`() = runBlocking {
        // This class's other side queries leave rows in the same file, so this one goes under a session of its own.
        val session = "sess-perf-row"
        post(stream = true, session = session)

        // The head records the row AFTER the answer's last byte has gone out (TurnDriver.answerLocally), and the
        // write itself is queued on AsyncFileIo, so the client can hold the whole answer before the row is even
        // queued: drain, then look, until the row is on disk or ten seconds pass.
        val deadline = System.nanoTime() + 10.seconds.inWholeNanoseconds
        var rows = emptyList<JsonObject>()
        while (rows.isEmpty() && System.nanoTime() < deadline) {
            assertTrue(AsyncFileIo.drain(), "the queued writes must drain")
            rows = if (Files.exists(perfFile)) {
                Files.readAllLines(perfFile).map { Json.parseToJsonElement(it).jsonObject }
                    .filter { it["session_id"]?.jsonPrimitive?.content == session }
            } else {
                emptyList()
            }
            if (rows.isEmpty()) delay(50.milliseconds)
        }
        val row = rows.single()
        assertEquals("1", row.getValue("activity_query").toString(), row.toString())
        assertEquals("1", row.getValue("local_step").toString(), "no turn figure may count the answer: $row")
        assertEquals("ok", row.getValue("outcome").jsonPrimitive.content)
        assertEquals("gpt-5.6-sol", row.getValue("model").jsonPrimitive.content)
    }

    @Test
    fun `a server's notice is the whole answer, streamed or not, and no upstream turn follows`() =
        runBlocking {
            val before = mock.upstreamBodies.size
            val notice = "This laptop runs splice 0.5.0; run `splice upgrade`."
            val ask = """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,""" +
                """"messages":[{"role":"user","content":"fix it"}]}"""
            val sse = client.post("http://127.0.0.1:$port/v1/messages") {
                header("Content-Type", "application/json")
                header(SERVED_NOTICE_HEADER, notice)
                setBody(ask)
            }.bodyAsText()
            assertTrue(sse.contains("event: message_start"), sse)
            assertTrue(sse.contains("splice upgrade"), sse)
            assertTrue(sse.contains("\"stop_reason\":\"end_turn\""), sse)
            assertTrue(sse.contains("event: message_stop"), sse)
            val json = client.post("http://127.0.0.1:$port/v1/messages") {
                header("Content-Type", "application/json")
                header(SERVED_NOTICE_HEADER, notice)
                setBody(ask.replace("\"stream\":true", "\"stream\":false"))
            }.bodyAsText()
            assertTrue(json.contains("splice 0.5.0"), json)
            assertTrue(json.contains("\"stop_reason\":\"end_turn\""), json)
            assertEquals(before, mock.upstreamBodies.size, "no upstream turn may happen for a notice")
        }

    // #791: an operator's notice in any language reaches the head percent-encoded, and is answered as it was written.
    @Test
    fun `a notice the listener encoded is answered in its own words, accents and dashes included`() = runBlocking {
        val before = mock.upstreamBodies.size
        val notice = "Atualize o cliente — versão 0.9.3."
        val ask = """{"model":"claude-codex--gpt-5.6-sol","stream":false,"max_tokens":64,""" +
            """"messages":[{"role":"user","content":"fix it"}]}"""
        val json = client.post("http://127.0.0.1:$port/v1/messages") {
            header("Content-Type", "application/json")
            header(SERVED_NOTICE_HEADER, ServedNoticeText().encode(notice))
            setBody(ask)
        }.bodyAsText()
        val said = Json.parseToJsonElement(json).jsonObject.getValue("content").jsonArray
            .map { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }
        assertTrue(notice in said, json)
        assertEquals(before, mock.upstreamBodies.size, "no upstream turn may happen for a notice")
    }

    @Test
    fun `the non-stream side query gets the same answer as one JSON body`() = runBlocking {
        val before = mock.upstreamBodies.size
        val json = post(stream = false)
        assertTrue(json.contains("\"text\":\"Reading runAgent.ts\""), json)
        assertTrue(json.contains("\"stop_reason\":\"end_turn\""), json)
        assertTrue(json.contains("\"usage\":"), "the synthesized answer must carry a usage block: $json")
        assertTrue(MESSAGE_ID.containsMatchIn(json), "the message id must match the shape the client parses: $json")
        assertEquals(before, mock.upstreamBodies.size, "no upstream turn may happen for the side query")
    }
}

private val MESSAGE_ID = Regex("\"id\":\"msg_[0-9]+_[0-9]+\"")
