// The gateway as Codex and the ChatGPT app meet it, on a real daemon with a scripted ChatGPT backend behind it:
// - `POST /gateway/v1/responses` answers with the backend's own event stream, byte for byte, so the events Codex needs
//   in the order it needs them (an item before its text, an ending with its token total) are the backend's own.
// - The request goes on as the client sent it, a tool call's round trip included, under the id the backend runs the
//   model as and on the login splice holds, never on the key the client presented.
// - `GET /gateway/v1/models?client_version=` answers in Codex's list shape with every field Codex requires on every
//   entry, and hides the models Codex ships that the gateway lists under other ids or does not serve.
// - A request that asks for no stream is answered with the backend's whole response as JSON, and counted like a stream.
// - A row the backend wrote for a newer Codex is listed without the values that would cost an installed Codex the list.
// - A key the gateway does not hold, a model nobody serves, a model whose provider does not relay Responses and a
//   request that names its weights are each refused by name in OpenAI's error shape, and a refusal of the backend's
//   own comes back as the backend sent it.
//
// The requests and the event stream are the ones Codex 0.180 sent and accepted on Jan 1, 2027, cut down to their
// shape: the prompts and tool descriptions of the recorded requests are not here.
package splice.app.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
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
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** One request the scripted backend received. */
private data class Received(val headers: Map<String, String>, val body: JsonObject)

/** What the scripted backend answers a Responses request with. */
private data class Scripted(val status: Int, val body: String, val headers: Map<String, String> = emptyMap())

/** A ChatGPT backend that lists its models in Codex's own shape and answers each Responses request with the next
 *  scripted answer. */
private class ScriptedBackend {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    private val json = Json { ignoreUnknownKeys = true }
    val received = CopyOnWriteArrayList<Received>()
    val answers = ConcurrentLinkedQueue<Scripted>()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = pool
        server.createContext("/") { exchange ->
            if (exchange.requestURI.path.endsWith("/models")) {
                answer(exchange, Scripted(200, BACKEND_MODELS, mapOf("Content-Type" to "application/json")))
            } else {
                val headers = exchange.requestHeaders.entries.associate { (name, values) ->
                    name.lowercase() to values.joinToString(",")
                }
                val body = json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
                received.add(Received(headers, body))
                answer(exchange, answers.poll() ?: Scripted(500, """{"error":{"message":"nothing scripted"}}"""))
            }
        }
        server.start()
    }

    private fun answer(exchange: HttpExchange, scripted: Scripted) {
        scripted.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
        val bytes = scripted.body.toByteArray()
        exchange.sendResponseHeaders(scripted.status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

internal class GatewayResponsesRouteTest {
    private val json = Json { ignoreUnknownKeys = true }

    @TempDir
    lateinit var tmp: Path

    private val backend = ScriptedBackend()
    private val claude = ScriptedBackend()
    private val grok = ScriptedBackend()
    private val client = HttpClient(CIO)
    private lateinit var daemon: Daemon
    private lateinit var statePaths: StatePaths
    private lateinit var base: String

    @BeforeEach
    fun start() {
        val controlPort = TestPorts.reserve()
        val claudePort = TestPorts.reserve()
        val codexPort = TestPorts.reserve()
        val grokPort = TestPorts.reserve()
        statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        Files.createDirectories(statePaths.stateDir)
        daemon = Daemon(
            topology = TopologyLoader.parse(daemonToml(controlPort, claudePort, codexPort, grokPort)),
            statePaths = statePaths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        runBlocking { daemon.start() }
        awaitListening(controlPort, claudePort, codexPort, grokPort)
        base = "http://127.0.0.1:$controlPort"
    }

    @AfterEach
    fun stop() {
        runBlocking { daemon.stop() }
        backend.stop()
        claude.stop()
        grok.stop()
        client.close()
    }

    @Test
    fun `a Responses request is answered with the backend's own stream and its token total`() = runBlocking {
        backend.answers.add(stream(TEXT_STREAM))

        val response = responses(terminalKey(), turn("gpt-6.2-sol"))
        val body = response.bodyAsText()

        assertEquals(200, response.status.value, body)
        val type = response.headers["Content-Type"].orEmpty()
        assertTrue(type.startsWith("text/event-stream"), "answered as $type")
        assertEquals(TEXT_STREAM, body, "the stream is the backend's own, byte for byte")
        val events = events(body)
        assertEquals(
            listOf(
                "response.created",
                "response.output_item.added",
                "response.content_part.added",
                "response.output_text.delta",
                "response.output_text.done",
                "response.output_item.done",
                "response.completed",
            ),
            events.map { it.str("type") },
        )
        val usage = events.last().getValue("response").jsonObject.getValue("usage").jsonObject
        assertEquals(11, usage.getValue("total_tokens").jsonPrimitive.int)
    }

    @Test
    fun `the request goes on as the client sent it, on the login splice holds`() = runBlocking {
        backend.answers.add(stream(TEXT_STREAM))
        val key = terminalKey()
        val asked = turn("claude-codex--gpt-6.2-sol")

        val response = responses(key, asked)
        assertEquals(200, response.status.value, response.bodyAsText())

        val sent = backend.received.single()
        assertEquals("gpt-6.2-sol", sent.body.str("model"), "the backend is asked for the id it runs the model as")
        assertEquals(asked - "model", JsonObject(sent.body - "model"), "every other field is the client's own")
        assertEquals("Bearer codex-tok", sent.headers["authorization"], "the login is splice's, never the client's key")
        assertFalse(sent.headers.values.any { key in it }, "the gateway's key stays at the gateway")
        assertEquals(TURN_METADATA, sent.headers["x-codex-turn-metadata"])
        assertEquals("remote_compaction_v2", sent.headers["x-codex-beta-features"])
        assertEquals(SESSION, sent.headers["session-id"])
        assertEquals(SESSION, sent.headers["thread-id"])
        assertNull(sent.headers["originator"], "the client's name for itself is not splice's to send")
        assertEquals("turn-state-1", response.headers["x-codex-turn-state"], "the client is given what it echoes next")
        assertNull(response.headers["x-models-etag"], "the backend's model list is not the list this client reads")
    }

    @Test
    fun `a tool call and its result go round as the client sent them`() = runBlocking {
        backend.answers.add(stream(TOOL_STREAM))
        backend.answers.add(stream(TEXT_STREAM))
        val key = terminalKey()

        val first = responses(key, turn("gpt-6.2-sol")).bodyAsText()
        val call = events(first).first { it.str("type") == "response.output_item.done" }.getValue("item").jsonObject
        assertEquals("function_call", call.str("type"))
        val result = """{"type":"function_call_output","call_id":"${call.str("call_id")}","output":"tool-ok"}"""
        val second = turn("gpt-6.2-sol", extra = listOf(call.toString(), result))

        val answered = responses(key, second)
        assertEquals(200, answered.status.value)
        assertEquals("response.completed", events(answered.bodyAsText()).last().str("type"))

        val replayed = backend.received.last().body.getValue("input").jsonArray.map { it.jsonObject }.takeLast(2)
        assertEquals(listOf("function_call", "function_call_output"), replayed.map { it.str("type") })
        assertEquals(listOf("call_resp_1", "call_resp_1"), replayed.map { it.str("call_id") })
        assertEquals("tool-ok", replayed.last().str("output"))
    }

    @Test
    fun `the model list in Codex's shape has every required field on every entry`() = runBlocking {
        val models = codexModels(terminalKey())

        assertTrue(models.isNotEmpty())
        for (entry in models) {
            REQUIRED_FIELDS.forEach { field -> assertTrue(field in entry, "${entry["slug"]} lacks $field: $entry") }
            assertTrue(entry.str("visibility") in setOf("list", "hide"), entry.toString())
            entry.getValue("supported_reasoning_levels").jsonArray.map { it.jsonObject }.forEach { level ->
                assertTrue("effort" in level && "description" in level, entry.toString())
            }
            val truncation = entry.getValue("truncation_policy").jsonObject
            assertTrue("mode" in truncation && "limit" in truncation, entry.toString())
            assertTrue(entry.getValue("experimental_supported_tools") is JsonArray, entry.toString())
            assertTrue(entry.getValue("supported_in_api").jsonPrimitive.boolean || entry.str("visibility") == "hide")
            assertTrue(entry.getValue("base_instructions").jsonPrimitive.isString, entry.toString())
        }
        val priorities = models.map { it.getValue("priority").jsonPrimitive.int }
        assertEquals((1..models.size).toList(), priorities, "the order of the list is the order Codex shows")
    }

    @Test
    fun `the list shows the gateway's models and hides the ones Codex ships`() = runBlocking {
        val models = codexModels(terminalKey())
        val shown = models.filter { it.str("visibility") == "list" }
        val hidden = models.filter { it.str("visibility") == "hide" }.associateBy { it.str("slug") }

        assertEquals(listOf("GPT-6.2 Sol"), shown.map { it.str("display_name") }, "only a model that answers Responses")
        assertFalse(shown.single().str("slug") in CODEX_SHIPS, "the model is listed under the gateway's one id for it")
        assertTrue(CODEX_SHIPS.all { it in hidden }, "every model Codex ships is hidden: ${hidden.keys}")
        assertFalse(models.any { "claude-opus" in it.str("slug") }, "a model served over another API is not listed")

        // The model the gateway serves keeps what its backend says of it under both ids: the backend's own row, its
        // instructions included, so a request Codex makes by the shipped id still knows the model it runs.
        for (entry in listOf(shown.single(), hidden.getValue("gpt-6.2-sol"))) {
            assertEquals("You are a scripted model.", entry.str("base_instructions"), entry.toString())
            // A level Codex has no name for is the backend's to offer: Codex 0.180 keeps it, so the list does.
            val levels = entry.getValue("supported_reasoning_levels").jsonArray.map { it.jsonObject.str("effort") }
            assertEquals(listOf("low", "high", "turbo"), levels)
            val tools = entry.getValue("experimental_supported_tools").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("clock"), tools)
            assertFalse("upgrade" in entry, "the backend's nudge to another model names an id the gateway hides")
        }
        assertEquals("", hidden.getValue("gpt-6-luna").str("base_instructions"), "a model nobody serves is bare")
    }

    @Test
    fun `a row written for a newer Codex is listed without what an installed Codex would not take`() = runBlocking {
        val entry = codexModels(terminalKey()).single { it.str("visibility") == "list" }

        // Each of these costs Codex 0.180 the whole list: a value it does not know in a field of fixed values, an
        // entry it cannot read, a reasoning level without its description.
        assertFalse("default_verbosity" in entry, "a verbosity Codex does not know is left out: $entry")
        assertFalse("apply_patch_tool_type" in entry, "a patch tool Codex does not know is left out: $entry")
        assertEquals("text", entry.str("web_search_tool_type"), "a value Codex knows is the backend's own")
        assertEquals(listOf("text"), entry.getValue("input_modalities").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("priority"), entry.getValue("service_tiers").jsonArray.map { it.jsonObject.str("id") })
        val turbo = entry.getValue("supported_reasoning_levels").jsonArray.map { it.jsonObject }.last()
        assertEquals("turbo", turbo.str("effort"))
        assertTrue(turbo.str("description").isNotBlank(), "a level is listed with a description: $turbo")
        assertEquals("unified_exec", entry.str("shell_type"))
    }

    @Test
    fun `a request that asks for no stream is answered with the whole response as JSON and counted`() = runBlocking {
        backend.answers.add(Scripted(200, WHOLE_RESPONSE, mapOf("Content-Type" to "application/json")))

        val response = responses(terminalKey(), JsonObject(turn("gpt-6.2-sol") + ("stream" to JsonPrimitive(false))))
        val body = response.bodyAsText()

        assertEquals(200, response.status.value, body)
        val type = response.headers["Content-Type"].orEmpty()
        assertTrue(type.startsWith("application/json"), "a JSON answer is told as JSON, answered as $type")
        assertEquals(WHOLE_RESPONSE, body, "the response is the backend's own, byte for byte")
        assertEquals(false, backend.received.single().body.getValue("stream").jsonPrimitive.boolean)

        val row = awaitModelRows().single { it.str("key") == "gpt-6.2-sol" }
        assertEquals(10, row.getValue("input_tokens").jsonPrimitive.int, row.toString())
        assertEquals(1, row.getValue("output_tokens").jsonPrimitive.int, row.toString())
        assertEquals(0, row.getValue("failed_requests").jsonPrimitive.int, "an answered request is not a failed one")
    }

    @Test
    fun `a request that names its weights is refused and nothing is sent`() = runBlocking {
        for (named in listOf("a".repeat(DIGEST_CHARS), "not-a-digest")) {
            val response = client.post("$base/gateway/v1/responses") {
                header("Authorization", "Bearer ${terminalKey()}")
                header("Content-Type", "application/json")
                header("X-Torad-Requested-Model-SHA256", named)
                setBody(turn("gpt-6.2-sol").toString())
            }

            assertEquals(400, response.status.value, response.bodyAsText())
            val error = json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error").jsonObject
            assertTrue("weights" in error.str("message"), error.toString())
        }
        assertTrue(backend.received.isEmpty(), "an answer that cannot prove its weights is never asked for")
    }

    @Test
    fun `a model of a provider that routes each conversation itself is refused by name`() = runBlocking {
        val response = responses(terminalKey(), turn("grok-5"))

        assertEquals(400, response.status.value, response.bodyAsText())
        val message = json.parseToJsonElement(response.bodyAsText()).jsonObject
            .getValue("error").jsonObject.str("message")
        assertTrue("\"grok-5\"" in message && "Responses" in message, message)
        assertTrue(grok.received.isEmpty())
        assertFalse(codexModels(terminalKey()).any { "grok" in it.str("slug") }, "and is not in the list Codex reads")
    }

    @Test
    fun `a key the gateway does not hold is refused as OpenAI refuses one`() = runBlocking {
        val mgmt = MgmtKey(statePaths).get()
        for (key in listOf("not-a-key", mgmt)) {
            val sent = responses(key, turn("gpt-6.2-sol"))
            val listed = client.get("$base/gateway/v1/models?client_version=0.180.0") {
                header("Authorization", "Bearer $key")
            }
            for (response in listOf(sent, listed)) {
                assertEquals(401, response.status.value)
                val error = json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error").jsonObject
                assertEquals("invalid_api_key", error.str("code"))
                assertTrue(error.str("message").startsWith("splice gateway: "), error.toString())
            }
        }
        assertTrue(backend.received.isEmpty(), "nothing is sent on for a caller the gateway does not know")
    }

    @Test
    fun `a model nobody serves is refused by name and nothing is sent`() = runBlocking {
        // The name Codex asks for on its own for a thread's title, which this backend does not list.
        val response = responses(terminalKey(), turn("gpt-6-luna"))

        assertEquals(400, response.status.value)
        val error = json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error").jsonObject
        assertTrue("\"gpt-6-luna\"" in error.str("message"), error.toString())
        assertEquals("invalid_request_error", error.str("type"))
        assertTrue(backend.received.isEmpty())
    }

    @Test
    fun `a model whose provider does not speak Responses is refused by name`() = runBlocking {
        val response = responses(terminalKey(), turn("claude-opus-5-5"))

        assertEquals(400, response.status.value)
        val message = json.parseToJsonElement(response.bodyAsText()).jsonObject
            .getValue("error").jsonObject.str("message")
        assertTrue("\"claude-opus-5-5\"" in message && "Responses" in message, message)
        assertTrue(claude.received.isEmpty() && backend.received.isEmpty())
    }

    @Test
    fun `a request the backend refuses reaches the client as the backend's own error`() = runBlocking {
        val refusal = """{"error":{"message":"Unsupported parameter: 'bogus'","type":"invalid_request_error",""" +
            """"param":"bogus","code":"unsupported_parameter"}}"""
        backend.answers.add(Scripted(400, refusal, mapOf("Content-Type" to "application/json")))

        val response = responses(terminalKey(), turn("gpt-6.2-sol"))

        assertEquals(400, response.status.value)
        assertEquals(json.parseToJsonElement(refusal), json.parseToJsonElement(response.bodyAsText()))
    }

    @Test
    fun `a refusal of the backend's own keeps its status and its code`() = runBlocking {
        // A Responses client takes a different path on each of these, by the status and the `code`.
        val missing = """{"error":{"message":"The model does not exist.","type":"invalid_request_error",""" +
            """"param":null,"code":"model_not_found"}}"""
        val spent = """{"error":{"message":"You exceeded your current quota.","type":"insufficient_quota",""" +
            """"param":null,"code":"insufficient_quota"}}"""
        for ((status, refusal) in listOf(404 to missing, 429 to spent)) {
            val reply = mapOf("Content-Type" to "application/json", "Retry-After" to "7")
            backend.answers.add(Scripted(status, refusal, reply))

            val response = responses(terminalKey(), turn("gpt-6.2-sol"))

            assertEquals(status, response.status.value, response.bodyAsText())
            assertEquals(json.parseToJsonElement(refusal), json.parseToJsonElement(response.bodyAsText()))
            assertEquals("7", response.headers["Retry-After"], "the wait the backend named is the client's to keep")
        }
    }

    @Test
    fun `a relayed request leaves a Requests row with the tokens the backend reported`() = runBlocking {
        backend.answers.add(stream(TEXT_STREAM))
        responses(terminalKey(), turn("gpt-6.2-sol")).bodyAsText()

        val row = awaitModelRows().single { it.str("key") == "gpt-6.2-sol" }
        assertEquals(1, row.getValue("requests").jsonPrimitive.int, row.toString())
        assertEquals(10, row.getValue("input_tokens").jsonPrimitive.int, row.toString())
        assertEquals(1, row.getValue("output_tokens").jsonPrimitive.int, row.toString())
        assertEquals(0, row.getValue("failed_requests").jsonPrimitive.int, row.toString())
    }

    /** The provider's requests by model, as Activity reads them, once the request's row is written. */
    private suspend fun awaitModelRows(): List<JsonObject> = withTimeout(SETTLES) {
        var rows = modelRows()
        while (rows.isEmpty()) {
            delay(POLL)
            rows = modelRows()
        }
        rows
    }

    private suspend fun modelRows(): List<JsonObject> {
        val text = client.get("$base/api/perf/turns?head=codex&since=0") {
            header("Authorization", "Bearer ${MgmtKey(statePaths).get()}")
        }.bodyAsText()
        val head = json.parseToJsonElement(text).jsonObject.getValue("heads").jsonArray.firstOrNull()?.jsonObject
        return head?.get("usage")?.jsonObject?.get("models")?.jsonArray?.map { it.jsonObject }.orEmpty()
    }

    /** The list once the provider's own list has reached the catalog, which it does in the background at start. */
    private suspend fun codexModels(key: String): List<JsonObject> = withTimeout(SETTLES) {
        var models = listed(key)
        while (models.none { it.str("slug") == "gpt-6.2-sol" && it.str("base_instructions").isNotEmpty() }) {
            delay(POLL)
            models = listed(key)
        }
        models
    }

    private suspend fun listed(key: String): List<JsonObject> {
        val response = client.get("$base/gateway/v1/models?client_version=0.180.0") {
            header("Authorization", "Bearer $key")
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        val page = json.parseToJsonElement(body).jsonObject
        assertEquals(setOf("models"), page.keys, "Codex takes `{\"models\":[…]}` and no other list")
        return page.getValue("models").jsonArray.map { it.jsonObject }
    }

    private suspend fun responses(key: String, body: JsonObject): HttpResponse =
        client.post("$base/gateway/v1/responses") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            header("Accept", "text/event-stream")
            header("originator", "codex_exec")
            header("x-codex-beta-features", "remote_compaction_v2")
            header("x-codex-turn-metadata", TURN_METADATA)
            header("x-client-request-id", SESSION)
            header("session-id", SESSION)
            header("thread-id", SESSION)
            setBody(body.toString())
        }

    /** A request in the shape Codex 0.180 sends: two developer messages ahead of the user's, its tools, and the keys
     *  it sets on every request. [extra] are items appended to `input`, as a tool call's replay is. */
    private fun turn(model: String, extra: List<String> = emptyList()): JsonObject {
        val input = listOf(
            """{"type":"message","role":"developer","content":[{"type":"input_text","text":"instructions"}]}""",
            """{"type":"message","role":"developer","content":[{"type":"input_text","text":"environment"}]}""",
            """{"type":"message","role":"user","content":[{"type":"input_text","text":"Reply with ok."}]}""",
        ) + extra
        val tool = """{"type":"function","name":"exec_command","description":"Runs a command.","strict":false,""" +
            """"parameters":{"type":"object","properties":{"cmd":{"type":"string"}},"required":["cmd"]}}"""
        return json.parseToJsonElement(
            """{"model":"$model","stream":true,"input":[${input.joinToString(",")}],"tools":[$tool],""" +
                """"tool_choice":"auto","parallel_tool_calls":true,"reasoning":{"summary":"auto"},"store":false,""" +
                """"include":["reasoning.encrypted_content"],"prompt_cache_key":"$SESSION",""" +
                """"client_metadata":{"session_id":"$SESSION","thread_id":"$SESSION","originator":"codex_exec"}}""",
        ).jsonObject
    }

    private fun stream(body: String) = Scripted(
        200,
        body,
        mapOf(
            "Content-Type" to "text/event-stream",
            "x-codex-turn-state" to "turn-state-1",
            "x-models-etag" to "backend-list-1",
        ),
    )

    private fun events(stream: String): List<JsonObject> =
        stream.lineSequence().filter { it.startsWith("data:") }
            .map { json.parseToJsonElement(it.removePrefix("data:").trim()).jsonObject }.toList()

    private fun terminalKey(): String =
        FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()

    private fun daemonToml(controlPort: Int, claudePort: Int, codexPort: Int, grokPort: Int): String {
        val grokKey = tmp.resolve("grok.json").also { Files.writeString(it, """{"api_key":"xai-key"}""") }
        val claudeKey = tmp.resolve("claude.json").also { Files.writeString(it, """{"api_key":"sk-claude"}""") }
        val login = tmp.resolve("codex.json").also {
            Files.writeString(it, """{"tokens":{"access_token":"codex-tok","account_id":"a","refresh_token":"r"}}""")
        }
        return """
            [daemon]
            control_port = $controlPort

            [providers.anthropic]
            dialect = "anthropic-passthrough"
            base_url = "${claude.baseUrl}"
            auth = { kind = "api-key", file = "${claudeKey.esc()}" }
            [[providers.anthropic.models]]
            id = "claude-opus-5-5"
            context_window = 1000000

            [providers.codex]
            dialect = "openai-responses"
            base_url = "${backend.baseUrl}"
            auth = { kind = "chatgpt-oauth", file = "${login.esc()}" }
            quirks = { account_id_header = true, cache_key = "first-message-hash", summary_field = true }
            [[providers.codex.models]]
            id = "gpt-6.2-sol"
            label = "GPT-6.2 Sol"
            context_window = 400000

            [providers.xai]
            dialect = "openai-responses"
            base_url = "${grok.baseUrl}"
            auth = { kind = "api-key", file = "${grokKey.esc()}" }
            [[providers.xai.models]]
            id = "grok-5"
            context_window = 400000

            [heads.xai]
            provider = "xai"
            port = $grokPort
            discovery_prefix = "claude-grok--"
            pinned_model = "grok-5"
            claude = { command = "claude-grok" }

            [heads.anthropic]
            provider = "anthropic"
            port = $claudePort
            discovery_prefix = "claude-anthropic--"
            pinned_model = "claude-opus-5-5"
            claude = { command = "claude-anthropic" }

            [heads.codex]
            provider = "codex"
            port = $codexPort
            discovery_prefix = "claude-codex--"
            pinned_model = "gpt-6.2-sol"
            claude = { command = "claudex" }
        """.trimIndent()
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private operator fun JsonObject.minus(key: String): JsonObject = JsonObject(filterKeys { it != key })

    private fun Path.esc() = toString().replace("\\", "/")
}

private val SETTLES = 20.seconds
private val POLL = 100.milliseconds

private const val DIGEST_CHARS = 64

private const val SESSION = "019f0000-aaaa-7bbb-8ccc-000000000001"
private const val TURN_METADATA = """{"turn_id":"turn-1","sandbox":"none"}"""

private val REQUIRED_FIELDS = listOf(
    "slug",
    "display_name",
    "supported_reasoning_levels",
    "shell_type",
    "visibility",
    "supported_in_api",
    "priority",
    "support_verbosity",
    "truncation_policy",
    "experimental_supported_tools",
    "base_instructions",
)

private val CODEX_SHIPS = listOf("gpt-6.3-astra", "gpt-6.2-sol", "gpt-6-luna", "gpt-5.5", "codex-auto-review")

private const val USAGE = """{"input_tokens":10,"input_tokens_details":{"cached_tokens":0},"output_tokens":1,""" +
    """"output_tokens_details":{"reasoning_tokens":0},"total_tokens":11}"""

private const val MESSAGE = """{"id":"msg_resp_1","type":"message","role":"assistant","status":"completed",""" +
    """"content":[{"type":"output_text","text":"ok","annotations":[]}]}"""

private const val TOOL_CALL = """{"id":"fc_resp_1","type":"function_call","status":"completed",""" +
    """"call_id":"call_resp_1","name":"exec_command","arguments":"{\"cmd\":\"echo tool-ok\"}"}"""

/** The whole response an upstream sends a request that asked for no stream. */
private const val WHOLE_RESPONSE = """{"id":"resp_1","object":"response","status":"completed","output":[$MESSAGE],""" +
    """"usage":$USAGE}"""

/** The stream Codex 0.180 took as a finished text answer. */
private val TEXT_STREAM = listOf(
    """{"type":"response.created","response":{"id":"resp_1","status":"in_progress"}}""",
    """{"type":"response.output_item.added","output_index":0,"item":{"id":"msg_resp_1","type":"message",""" +
        """"role":"assistant","status":"in_progress","content":[]}}""",
    """{"type":"response.content_part.added","item_id":"msg_resp_1","output_index":0,"content_index":0,""" +
        """"part":{"type":"output_text","text":"","annotations":[]}}""",
    """{"type":"response.output_text.delta","item_id":"msg_resp_1","output_index":0,"content_index":0,"delta":"ok"}""",
    """{"type":"response.output_text.done","item_id":"msg_resp_1","output_index":0,"content_index":0,"text":"ok"}""",
    """{"type":"response.output_item.done","output_index":0,"item":$MESSAGE}""",
    """{"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[$MESSAGE],""" +
        """"usage":$USAGE}}""",
).joinToString("") { event -> sse(event) }

/** The stream Codex 0.180 took as a tool call, which it ran and answered in its next request. */
private val TOOL_STREAM = listOf(
    """{"type":"response.created","response":{"id":"resp_1","status":"in_progress"}}""",
    """{"type":"response.output_item.added","output_index":0,"item":{"id":"fc_resp_1","type":"function_call",""" +
        """"status":"in_progress","call_id":"call_resp_1","name":"exec_command","arguments":""}}""",
    """{"type":"response.output_item.done","output_index":0,"item":$TOOL_CALL}""",
    """{"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[$TOOL_CALL],""" +
        """"usage":$USAGE}}""",
).joinToString("") { event -> sse(event) }

private fun sse(event: String): String {
    val type = Json.parseToJsonElement(event).jsonObject.getValue("type").jsonPrimitive.content
    return "event: $type\ndata: $event\n\n"
}

/** The backend's own model list, in the shape Codex reads: one model it serves, with its instructions, a nudge to
 *  another model, a place in the backend's own order, and what a backend writes for a Codex newer than 0.180: a
 *  reasoning level with no description, and values 0.180 does not know. */
private val BACKEND_MODELS = JsonObject(
    mapOf(
        "models" to JsonArray(
            listOf(
                Json.parseToJsonElement(
                    """{"slug":"gpt-6.2-sol","display_name":"GPT-6.2 Sol","description":"A scripted model.",""" +
                        """"default_reasoning_level":"low","supported_reasoning_levels":[""" +
                        """{"effort":"low","description":"Fast"},{"effort":"high","description":"Deep"},""" +
                        """{"effort":"turbo"}],""" +
                        """"default_verbosity":"loud","apply_patch_tool_type":"function",""" +
                        """"web_search_tool_type":"text","input_modalities":["text","hologram"],""" +
                        """"service_tiers":[{"id":"fast"},""" +
                        """{"id":"priority","name":"Priority","description":"Faster"}],""" +
                        """"shell_type":"unified_exec","visibility":"list","supported_in_api":true,"priority":7,""" +
                        """"upgrade":{"model":"gpt-6.3-astra"},"support_verbosity":true,""" +
                        """"truncation_policy":{"mode":"tokens","limit":10000},""" +
                        """"experimental_supported_tools":["clock"],"context_window":400000,""" +
                        """"base_instructions":"You are a scripted model.",""" +
                        """"model_messages":{"instructions_template":"You are a scripted model."}}""",
                ),
            ),
        ),
    ),
).toString().also { check(JsonPrimitive(it).isString) }
