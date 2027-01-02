// any-harness: `POST /gateway/v1/chat/completions` and the model list an OpenAI client asks, on a real daemon. A
// client that speaks OpenAI Chat Completions (OpenCode, Pi, an OpenAI SDK) is answered by the turn every caller of the
// gateway gets, whatever API the model's provider speaks, and reads the answer, a tool call and every refusal in its
// own shapes. Each test asks over HTTP with the terminal's key and asserts what the route returns and what the
// provider behind it was sent.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.desktop.chatgpt.ChatGptKey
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
import java.util.concurrent.TimeUnit

/** An OpenAI-compatible chat provider that answers each turn with the next scripted stream and keeps what it was
 *  sent, so a test can hand the gateway a tool call and read the conversation that came back. */
private class ScriptedChat {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val received = CopyOnWriteArrayList<JsonObject>()
    val answers = ConcurrentLinkedQueue<String>()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}/v1"

    init {
        server.executor = pool
        server.createContext("/") { exchange ->
            val sent = exchange.requestBody.readBytes().decodeToString()
            val (type, body) = if (exchange.requestMethod == "GET") {
                "application/json" to """{"data":[{"id":"tooly-1","object":"model"}]}"""
            } else {
                received.add(Json.parseToJsonElement(sent).jsonObject)
                "text/event-stream" to (answers.poll() ?: "")
            }
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", type)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

@Timeout(value = 120, unit = TimeUnit.SECONDS)
internal class GatewayChatCompletionsRouteTest {
    private val json = Json { ignoreUnknownKeys = true }

    @TempDir
    lateinit var tmp: Path

    private val alpha = FormatProvider(Format.MESSAGES, "alpha-1", "alpha-ok")
    private val beta = FormatProvider(Format.CHAT, "beta-1", "beta-ok")
    private val gamma = FormatProvider(Format.RESPONSES, "gamma-1", "gamma-ok")
    private val tooly = ScriptedChat()
    private val client = HttpClient(CIO)
    private lateinit var daemon: Daemon
    private lateinit var statePaths: StatePaths
    private lateinit var base: String

    @BeforeEach
    fun start() {
        val controlPort = TestPorts.reserve()
        statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        Files.createDirectories(statePaths.stateDir)
        daemon = Daemon(
            topology = TopologyLoader.parse(toml(controlPort)),
            statePaths = statePaths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        runBlocking { daemon.start() }
        awaitListening(controlPort)
        base = "http://127.0.0.1:$controlPort"
    }

    @AfterEach
    fun stop() {
        runBlocking { daemon.stop() }
        listOf(alpha, beta, gamma).forEach(FormatProvider::stop)
        tooly.stop()
        client.close()
    }

    @Test
    fun `a streamed completion is answered in chunks by a provider of each API, as the model the provider runs`() =
        runBlocking {
            for ((selector, provider, says) in served()) {
                val response = chat(ask(selector, stream = true, usage = true))
                assertEquals(200, response.status.value, selector)
                assertTrue(response.headers["Content-Type"].orEmpty().startsWith("text/event-stream"), selector)
                val stream = response.bodyAsText()
                val chunks = chunks(stream)
                assertEquals("[DONE]", stream.trim().lines().last().removePrefix("data:").trim(), selector)
                assertTrue(chunks.all { it.str("object") == "chat.completion.chunk" && it.str("model") == selector })
                assertEquals("assistant", delta(chunks.first()).str("role"), "the first chunk names the assistant")
                val text = chunks.mapNotNull { (deltaOrNull(it)?.get("content") as? JsonPrimitive)?.content }
                assertEquals(says, text.joinToString(""), "$selector: the provider's words, whole")
                val finished = chunks.single { finish(it) != null }
                assertEquals("stop", finish(finished), selector)
                val usage = chunks.last().getValue("usage").jsonObject
                assertEquals(emptyList<Any>(), chunks.last().getValue("choices").jsonArray.toList())
                assertEquals("2", usage.str("completion_tokens"), "$selector: the provider's own output count")
                assertEquals(
                    usage.str("prompt_tokens").toLong() + 2,
                    usage.str("total_tokens").toLong(),
                    "$selector: the total is the two counts",
                )
                assertTrue(provider.turns.last().body.contains("\"${selector.substringAfter("--")}\""), selector)
            }
        }

    @Test
    fun `a whole completion is one chat completion object with the text, the finish reason and the counts`() =
        runBlocking {
            for ((selector, _, says) in served()) {
                val response = chat(ask(selector, stream = false))
                assertEquals(200, response.status.value, selector)
                val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals("chat.completion", body.str("object"), selector)
                assertEquals(selector, body.str("model"))
                assertTrue(body.str("id").startsWith("chatcmpl-"), body.str("id"))
                val choice = body.getValue("choices").jsonArray.single().jsonObject
                assertEquals("assistant", choice.getValue("message").jsonObject.str("role"))
                assertEquals(says, choice.getValue("message").jsonObject.str("content"), selector)
                assertEquals("stop", choice.str("finish_reason"), selector)
                assertEquals("2", body.getValue("usage").jsonObject.str("completion_tokens"), selector)
            }
        }

    @Test
    fun `a streamed answer carries no usage chunk unless the request asks for one`() = runBlocking {
        val chunks = chunks(chat(ask("claude-beta--beta-1", stream = true, usage = false)).bodyAsText())
        assertTrue(chunks.none { "usage" in it }, "no chunk reports usage: $chunks")
        assertEquals("stop", finish(chunks.last()), "the last chunk is the one that finishes")
    }

    @Test
    fun `a tool call reaches the client as tool_calls, and its result goes back to the model under the same id`() =
        runBlocking {
            tooly.answers.add(
                frames(
                    """{"choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,""" +
                        """"id":"call_7","type":"function","function":{"name":"bash","arguments":""}}]}}]}""",
                    """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":""" +
                        """{"arguments":"{\"command\":\"echo hi\"}"}}]}}]}""",
                    """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
                    """{"choices":[],"usage":{"prompt_tokens":9,"completion_tokens":4,"total_tokens":13}}""",
                ),
            )
            val first = chunks(chat(toolAsk(USER_ASKS)).bodyAsText())
            val calls = first.mapNotNull { deltaOrNull(it)?.get("tool_calls")?.jsonArray?.single()?.jsonObject }
            assertEquals("call_7", calls.first().str("id"), "the call keeps the id the model gave it")
            assertEquals("function", calls.first().str("type"))
            assertEquals("bash", calls.first().getValue("function").jsonObject.str("name"))
            assertTrue(calls.all { it.str("index") == "0" }, "one call, at index 0: $calls")
            val arguments = calls.joinToString("") { it.getValue("function").jsonObject.str("arguments") }
            assertEquals("""{"command":"echo hi"}""", arguments, "the arguments arrive whole across the deltas")
            assertEquals("tool_calls", finish(first.single { finish(it) != null }))

            tooly.answers.add(
                frames(
                    """{"choices":[{"index":0,"delta":{"role":"assistant","content":"ran it"}}]}""",
                    """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
                ),
            )
            val replayed = USER_ASKS + "," +
                """{"role":"assistant","content":null,"tool_calls":[{"id":"call_7","type":"function",""" +
                """"function":{"name":"bash","arguments":"{\"command\":\"echo hi\"}"}}]},""" +
                """{"role":"tool","tool_call_id":"call_7","content":"hi\n"}"""
            val second = chunks(chat(toolAsk(replayed)).bodyAsText())
            val said = second.mapNotNull { (deltaOrNull(it)?.get("content") as? JsonPrimitive)?.content }
            assertEquals("ran it", said.joinToString(""))

            val sent = tooly.received.last()
            val tools = sent.getValue("tools").jsonArray.single().jsonObject.getValue("function").jsonObject
            assertEquals("bash", tools.str("name"), "the client's tool is offered to the model under its own name")
            val messages = sent.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals("be brief", messages.first { it.str("role") == "system" }.content(), "the system prompt")
            val call = messages.single { "tool_calls" in it }.getValue("tool_calls").jsonArray.single().jsonObject
            assertEquals("call_7", call.str("id"), "the model is shown its own call again")
            val result = messages.single { it.str("role") == "tool" }
            assertEquals("call_7", result.str("tool_call_id"), "and the result answers that call")
            assertEquals("hi\n", result.content())
        }

    @Test
    fun `a key the gateway does not hold is a 401 in OpenAI's shape, and nothing is sent`() = runBlocking {
        val management = MgmtKey(statePaths).get()
        for (key in listOf("sk-not-a-gateway-key", management)) {
            val response = chat(ask("claude-beta--beta-1", stream = true), key)
            assertEquals(401, response.status.value)
            val error = json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error").jsonObject
            assertEquals("invalid_api_key", error.str("code"))
            assertEquals("invalid_request_error", error.str("type"))
            assertTrue(error.str("message").startsWith("splice gateway: "), error.str("message"))
        }
        assertEquals(0, beta.turns.size, "no turn reached the provider")
    }

    @Test
    fun `the ChatGPT app's key, which opens the Responses route alone, is refused a chat completion`() = runBlocking {
        val app = ChatGptKey(statePaths.chatgptKeyFile) {}.get()

        val response = chat(ask("claude-beta--beta-1", stream = true), app)

        assertEquals(403, response.status.value)
        val error = json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error").jsonObject
        assertTrue("Responses route" in error.str("message"), error.str("message"))
        assertEquals(0, beta.turns.size, "no turn reached the provider")
    }

    @Test
    fun `a model the gateway does not serve and a request no turn can be made of are refused by name`() =
        runBlocking {
            val unserved = chat(ask("no-such-model", stream = true))
            assertEquals(400, unserved.status.value)
            val why = json.parseToJsonElement(unserved.bodyAsText()).jsonObject.getValue("error").jsonObject
            assertTrue("no-such-model" in why.str("message"), why.str("message"))
            assertEquals("invalid_request_error", why.str("type"))

            val two = chat("""{"model":"claude-beta--beta-1","n":2,"messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(400, two.status.value)
            val said = json.parseToJsonElement(two.bodyAsText()).jsonObject.getValue("error").jsonObject
            assertTrue("`n` is 2" in said.str("message"), said.str("message"))

            val audio = """{"model":"claude-beta--beta-1","messages":[{"role":"user","content":""" +
                """[{"type":"input_audio","input_audio":{"data":"AAAA","format":"wav"}}]}]}"""
            val part = chat(audio)
            assertEquals(400, part.status.value)
            assertTrue("input_audio" in part.bodyAsText(), "the part it cannot carry is named")
            assertEquals(0, beta.turns.size, "no turn reached the provider")
        }

    @Test
    fun `a provider's refusal comes back with its status in OpenAI's shape`() = runBlocking {
        beta.refusing = 400 to """{"error":{"message":"beta says no","type":"invalid_request_error"}}"""
        val response = chat(ask("claude-beta--beta-1", stream = true))
        assertEquals(400, response.status.value)
        assertTrue(response.headers["Content-Type"].orEmpty().startsWith("application/json"))
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(setOf("error"), body.keys, "OpenAI's error envelope and nothing of Anthropic's: $body")
        val error = body.getValue("error").jsonObject
        assertEquals("invalid_request_error", error.str("type"))
        assertTrue("beta says no" in error.str("message"), error.str("message"))
    }

    @Test
    fun `an OpenAI client lists the gateway's models, and is refused a key it does not hold in its own shape`() =
        runBlocking {
            val listed = client.get("$base/gateway/v1/models") { header("Authorization", "Bearer ${terminalKey()}") }
            assertEquals(200, listed.status.value)
            val page = json.parseToJsonElement(listed.bodyAsText()).jsonObject
            assertEquals("list", page.str("object"))
            val rows = page.getValue("data").jsonArray.map { it.jsonObject }
            assertTrue(rows.all { it.str("object") == "model" && "owned_by" in it && "created" in it }, "$rows")
            val ids = rows.map { it.str("id") }
            assertTrue(ids.containsAll(served().map { it.first }), "every model a completion runs is listed: $ids")

            val refused = client.get("$base/gateway/v1/models") { header("Authorization", "Bearer sk-wrong") }
            assertEquals(401, refused.status.value)
            val error = json.parseToJsonElement(refused.bodyAsText()).jsonObject.getValue("error").jsonObject
            assertEquals("invalid_api_key", error.str("code"))

            // Claude's clients say who they are on every request, and keep the refusal Claude Code reads.
            val claude = client.get("$base/gateway/v1/models") {
                header("Authorization", "Bearer sk-wrong")
                header("anthropic-version", "2023-06-01")
            }
            assertEquals(400, claude.status.value)
            assertEquals("error", json.parseToJsonElement(claude.bodyAsText()).jsonObject.str("type"))
        }

    /** The models the gateway serves here, one of each provider API: the selector, its provider and its words. */
    private fun served(): List<Triple<String, FormatProvider, String>> = listOf(
        Triple("claude-alpha--alpha-1", alpha, "alpha-ok"),
        Triple("claude-beta--beta-1", beta, "beta-ok"),
        Triple("claude-gamma--gamma-1", gamma, "gamma-ok"),
    )

    private fun ask(model: String, stream: Boolean, usage: Boolean = false): String {
        val options = if (usage) ""","stream_options":{"include_usage":true}""" else ""
        return """{"model":"$model","max_tokens":64,"stream":$stream$options,""" +
            """"messages":[{"role":"user","content":"hello"}]}"""
    }

    private fun toolAsk(messages: String): String =
        """{"model":"claude-tooly--tooly-1","stream":true,"max_completion_tokens":64,"tool_choice":"auto",""" +
            """"tools":[{"type":"function","function":{"name":"bash","description":"run a command",""" +
            """"parameters":{"type":"object","properties":{"command":{"type":"string"}},"required":["command"]}}}],""" +
            """"messages":[$messages]}"""

    private suspend fun chat(body: String, key: String = terminalKey()): HttpResponse =
        client.post("$base/gateway/v1/chat/completions") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            header("x-session-id", "ses_chat_route_test")
            setBody(body)
        }

    private fun frames(vararg chunks: String): String =
        chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    /** The chunks of a Chat Completions stream: every event's data but the `[DONE]` that ends it. */
    private fun chunks(stream: String): List<JsonObject> =
        stream.lineSequence().filter { it.startsWith("data:") }.map { it.removePrefix("data:").trim() }
            .filter { it != "[DONE]" }.map { json.parseToJsonElement(it).jsonObject }.toList()

    private fun deltaOrNull(chunk: JsonObject): JsonObject? =
        chunk.getValue("choices").jsonArray.firstOrNull()?.jsonObject?.get("delta")?.jsonObject

    private fun delta(chunk: JsonObject): JsonObject = deltaOrNull(chunk) ?: error("a chunk with no choice: $chunk")

    private fun finish(chunk: JsonObject): String? =
        chunk.getValue("choices").jsonArray.firstOrNull()?.jsonObject?.get("finish_reason")
            ?.takeUnless { it is JsonNull }?.jsonPrimitive?.content

    private fun terminalKey(): String =
        FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()

    private fun toml(controlPort: Int): String {
        val key = tmp.resolve("key.json").also { Files.writeString(it, """{"api_key":"fixture-key"}""") }
        fun provider(name: String, dialect: String, at: String) = """
            [providers.$name]
            dialect = "$dialect"
            base_url = "$at"
            auth = { kind = "api-key", file = "${key.toString().replace("\\", "/")}" }
            [[providers.$name.models]]
            id = "$name-1"
            context_window = 200000
        """.trimIndent()
        return listOf(
            "[daemon]\ncontrol_port = $controlPort",
            provider("alpha", "anthropic-passthrough", alpha.baseUrl),
            provider("beta", "openai-chat", beta.baseUrl),
            provider("gamma", "openai-responses", gamma.baseUrl),
            provider("tooly", "openai-chat", tooly.baseUrl),
        ).joinToString("\n\n")
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private fun JsonObject.content(): String = getValue("content").jsonPrimitive.content
}

private const val USER_ASKS =
    """{"role":"system","content":"be brief"},{"role":"user","content":[{"type":"text","text":"run echo hi"}]}"""
