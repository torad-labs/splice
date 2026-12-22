// Server mode's OpenAI route on a real daemon (docs/specs/server-mode.md, F4, openai-route). splice.toml names a
// provider that speaks openai-chat and serves its command; an OpenAI-style client with a person's key asks that
// command for its models and for completions, over the server's listener. What the provider's server is asked, and
// what the client reads of a stream, are the chat dialect's own here, wired the way the daemon wires them. The models
// are the door's catalog of the provider, which the daemon publishes from the provider's own list and splice.toml.
package splice.app.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.head.awaitListening
import splice.server.command.ServerCommand
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
open class ServerOpenAiDaemonTest {
    protected enum class Route { LEGACY, DIRECT, POOLED }
    protected open val route: Route = Route.LEGACY
    private val control = TestPorts.reserve()
    private val listen = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private lateinit var daemon: Daemon
    private lateinit var key: String
    private lateinit var vars: Map<String, String>

    /** One request as the provider's server got it. */
    private data class Asked(val path: String, val headers: Map<String, String>, val body: String)

    private val asked = CopyOnWriteArrayList<Asked>()

    /** The provider's server: it sends its usage frame only when the request asked for it, as OpenAI's API does. */
    private val box = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1") { exchange -> exchange.use(::answer) }
        createContext("/health") { exchange -> exchange.use { it.sendResponseHeaders(200, -1) } }
        start()
    }

    private fun answer(exchange: HttpExchange) {
        val body = exchange.requestBody.use { String(it.readBytes()) }
        val headers = exchange.requestHeaders.entries.associate { (name, values) -> name.lowercase() to values.first() }
        // Pool discovery also reads /v1/models. Only the client calls carry the test request marker.
        if (headers["x-test-request"] == "chat-client") asked += Asked(exchange.requestURI.toString(), headers, body)
        val sent = body.takeIf(String::isNotEmpty)?.let { Json.parseToJsonElement(it).jsonObject }
        val streamed = sent?.get("stream") == JsonPrimitive(true)
        val usage = sent?.get("stream_options")?.jsonObject?.get("include_usage") == JsonPrimitive(true)
        val answer = when {
            exchange.requestURI.path == "/v1/models" -> MODELS
            streamed -> listOfNotNull(WORD, USAGE.takeIf { usage }, DONE).joinToString("") { "$it\n\n" }
            else -> COMPLETION
        }.toByteArray()
        exchange.responseHeaders.add("Content-Type", if (streamed) "text/event-stream" else "application/json")
        exchange.sendResponseHeaders(200, answer.size.toLong())
        exchange.responseBody.write(answer)
    }

    private fun topologyText(keyFile: Path): String {
        val target = if (route == Route.LEGACY) "claude-team" else "box"
        val url = "http://127.0.0.1:${box.address.port}/v1"
        val location = if (route == Route.POOLED) "" else """base_url = "$url""""
        return """
            [daemon]
            control_port = $control

            [server]
            listen = "127.0.0.1:$listen"
            commands = ["$target", "other"]

            [server.aliases]
            "/v1" = "$target"

            [server.client]
            minimum = "9.0.0"

            [providers.box]
            dialect = "openai-chat"
            $location
            local = false
            auth = { kind = "api-key", file = "$keyFile" }
            extra_headers = { x-box-team = "blue" }
            forward_headers = ["x-team-tag", "x-test-request"]
            discovery = { exclude = ["hidden-*"] }

            [[providers.box.models]]
            id = "team-model"
            label = "team-model"
            context_window = 131072
            rates = { input = 1000000.0, cache_read = 0.0, output = 1000000.0 }

            [providers.box.overrides]
            maxRequestBytes = "512"

            [providers.other]
            dialect = "openai-chat"
            base_url = "$url"
            local = false
            auth = { kind = "api-key", file = "$keyFile" }
        """.trimIndent() + "\n" + routeText(url)
    }

    private fun routeText(url: String): String = when (route) {
        Route.DIRECT -> ""
        Route.POOLED -> """
            [[providers.box.upstreams]]
            name = "member"
            url = "$url"
        """.trimIndent() + "\n"
        Route.LEGACY -> """
            [heads.box]
            provider = "box"
            port = ${TestPorts.reserve()}
            discovery_prefix = "claude-box--"
            pinned_model = "team-model"
            [heads.box.claude]
            command = "claude-team"
        """.trimIndent() + "\n"
    }

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val keyFile = Files.writeString(tmp.resolve("box.key"), BOX_KEY)
        val toml = topologyText(keyFile)
        val config = Files.writeString(tmp.resolve("splice.toml"), toml)
        val state = tmp.resolve("state")
        daemon = Daemon(
            topology = TopologyLoader.parse(toml),
            statePaths = StatePaths(baseOverride = state),
            log = {},
            topologyPath = config,
        )
        runBlocking { daemon.start() }
        awaitListening(control, listen)
        vars = mapOf("SPLICE_CONFIG" to "$config", "SPLICE_STATE_DIR" to "$state", "HOME" to "$tmp")
        key = serve("key", "create", "--person", "ola@example.com")
        if (route == Route.POOLED) {
            runBlocking {
                val models = request("models", null)
                withTimeout(10_000) {
                    while (http.send(models, HttpResponse.BodyHandlers.ofString()).statusCode() != 200) {
                        delay(50.milliseconds)
                    }
                }
            }
        }
    }

    private fun serve(vararg args: String): String {
        val printed = StringBuilder()
        val made = ServerCommand(TerminalOutput { printed.appendLine(it) }, TerminalOutput { }, EnvReader { vars[it] })
            .run(args.toList())
        assertEquals(0, made, printed.toString())
        return printed.lines().first()
    }

    @AfterAll
    fun tearDown() {
        if (::daemon.isInitialized) runBlocking { daemon.stop() }
        box.stop(0)
    }

    private fun request(
        path: String,
        body: String?,
        bearer: String? = key,
        own: Map<String, String> = emptyMap(),
    ): HttpRequest {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen/v1/$path"))
            .method(if (body == null) "GET" else "POST", publisher)
            .header("Content-Type", "application/json")
            .header("x-test-request", "chat-client")
        bearer?.let { request.header("Authorization", "Bearer $it") }
        own.forEach { (name, value) -> request.header(name, value) }
        return request.build()
    }

    /** The `data:` lines a streamed completion asked with [options] as its `stream_options` answers with, and the
     *  request the provider's server got for it. */
    private fun streamed(options: String?): Pair<List<String>, Asked> {
        val extra = options?.let { ""","stream_options":$it""" }.orEmpty()
        val body = """{"model":"team-model","stream":true,"messages":[{"role":"user","content":"hi"}]$extra}"""
        val before = asked.size
        val answer = http.send(request("chat/completions", body), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode(), answer.body())
        assertTrue(answer.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"))
        return answer.body().lines().filter { it.startsWith("data:") } to asked[before]
    }

    private fun usageAsked(asked: Asked): Boolean {
        val options = Json.parseToJsonElement(asked.body).jsonObject.getValue("stream_options").jsonObject
        return options["include_usage"] == JsonPrimitive(true)
    }

    @Test
    fun `a streamed completion always asks the server for usage, and only a client that asked reads the usage frame`() {
        val (plain, plainAsked) = streamed(options = null)
        assertEquals(listOf(WORD, DONE), plain)
        assertTrue(usageAsked(plainAsked))

        val (declined, declinedAsked) = streamed("""{"include_usage":false}""")
        assertEquals(listOf(WORD, DONE), declined)
        assertTrue(usageAsked(declinedAsked))

        val (wanted, wantedAsked) = streamed("""{"include_usage":true}""")
        assertEquals(listOf(WORD, USAGE, DONE), wanted)
        assertTrue(usageAsked(wantedAsked))
    }

    @Test
    fun `a completion goes to the provider's server as it was sent, under the provider's key and headers`() {
        val sent = """{ "model":"team-model",  "messages":[{"role":"user","content":"olá"}], "seed": 7 }"""
        val before = asked.size
        val answer = http.send(request("chat/completions", sent), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode(), answer.body())
        assertEquals(COMPLETION, answer.body())
        val got = asked[before]
        assertEquals("/v1/chat/completions", got.path)
        assertEquals(sent, got.body)
        assertEquals("Bearer $BOX_KEY", got.headers["authorization"])
        assertEquals("blue", got.headers["x-box-team"])
        assertFalse(got.headers.values.any { key in it }, "the person's key stays on the server's machine")
    }

    @Test
    fun `of a client's headers the provider's server gets the ones forward_headers names, and the key in none`() {
        // Continue's OpenAI provider sends the person's key as `api-key` too; the rest is what any client carries.
        val own = mapOf(
            "api-key" to key,
            "x-team-tag" to "research",
            "Cookie" to "session=abc",
            "x-seat" to "7",
        )
        for ((path, body) in listOf("chat/completions" to CHAT)) {
            val before = asked.size
            val answer = http.send(request(path, body, own = own), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, answer.statusCode(), answer.body())
            val got = asked[before].headers
            assertEquals("Bearer $BOX_KEY", got["authorization"], path)
            assertEquals("research", got["x-team-tag"], path)
            assertEquals("blue", got["x-box-team"], path)
            val withheld = setOf("api-key", "cookie", "x-seat")
            assertEquals(emptySet<String>(), got.keys intersect withheld, path)
            assertFalse(got.values.any { key in it }, "the person's key stays on the server's machine ($path)")
        }
    }

    /** The models list a key holder reads once the catalog the daemon publishes holds the provider's model: a pool's
     *  is published once a member's list has been checked. */
    private fun listed(): JsonObject = runBlocking {
        withTimeout(10_000) {
            var listed: JsonObject? = null
            while (listed == null) {
                val answer = http.send(request("models", body = null), HttpResponse.BodyHandlers.ofString())
                listed = answer.body().takeIf { answer.statusCode() == 200 }
                    ?.let { Json.parseToJsonElement(it).jsonObject }
                    ?.takeIf { it.getValue("data").jsonArray.isNotEmpty() }
                if (listed == null) delay(50.milliseconds)
            }
            checkNotNull(listed)
        }
    }

    @Test
    fun `the models list is the door's catalog of the provider, by the ids a completion sends on, for a key holder`() {
        val before = asked.size
        val body = listed()
        // Both kinds of client read it: OpenAI's SDKs `object` and each row's `object`, `created` and `owned_by`,
        // Anthropic's `has_more`, `first_id`, `last_id` and each row's `type`, `display_name` and `created_at`.
        assertEquals("list", body.getValue("object").jsonPrimitive.content)
        assertEquals(JsonPrimitive(false), body["has_more"])
        val row = body.getValue("data").jsonArray.single().jsonObject
        // The provider's server lists hidden-model too; its discovery filter keeps it out of the catalog.
        assertEquals("team-model", row.getValue("id").jsonPrimitive.content)
        assertEquals("team-model", body.getValue("first_id").jsonPrimitive.content)
        assertTrue(row.getValue("display_name").jsonPrimitive.content.isNotBlank())
        assertEquals("model", row.getValue("object").jsonPrimitive.content)
        assertEquals("model", row.getValue("type").jsonPrimitive.content)
        assertEquals("box", row.getValue("owned_by").jsonPrimitive.content)
        assertTrue(row.getValue("created").jsonPrimitive.content.toLong() > 0)
        assertTrue(row.getValue("created_at").jsonPrimitive.isString)
        assertEquals(before, asked.size, "the list is the door's catalog, and the provider's server is asked nothing")

        // A model the list holds runs a completion on this route, sent on by the id it is listed by.
        val completed = http.send(request("chat/completions", CHAT), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, completed.statusCode(), completed.body())
        assertEquals(row["id"], Json.parseToJsonElement(asked.last().body).jsonObject["model"])

        val counted = asked.size
        val refused = http.send(request("models", body = null, bearer = null), HttpResponse.BodyHandlers.ofString())
        assertEquals(401, refused.statusCode())
        assertEquals(setOf("error"), Json.parseToJsonElement(refused.body()).jsonObject.keys, refused.body())
        assertEquals(counted, asked.size, "a caller without a key reaches no server")

        if (route == Route.LEGACY) assertLegacyAnthropicModels(counted)
    }

    /** A legacy head asked with `anthropic-version` answers from the published catalog too, in both list shapes, under
     *  the head's discovery-wrapped id. */
    private fun assertLegacyAnthropicModels(askedBefore: Int) {
        val answer = http.send(
            request("models", body = null, own = mapOf("anthropic-version" to "2023-06-01")),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, answer.statusCode(), answer.body())
        val body = Json.parseToJsonElement(answer.body()).jsonObject
        assertEquals("list", body.getValue("object").jsonPrimitive.content)
        assertEquals(JsonPrimitive(false), body["has_more"])
        val row = body.getValue("data").jsonArray.single().jsonObject
        assertEquals("claude-box--team-model", row.getValue("id").jsonPrimitive.content)
        assertEquals("claude-box--team-model", body.getValue("first_id").jsonPrimitive.content)
        assertEquals("claude-box--team-model", body.getValue("last_id").jsonPrimitive.content)
        assertEquals("model", row.getValue("type").jsonPrimitive.content)
        assertEquals("model", row.getValue("object").jsonPrimitive.content)
        assertEquals("box", row.getValue("owned_by").jsonPrimitive.content)
        assertTrue(row.getValue("created").jsonPrimitive.content.toLong() > 0)
        assertTrue(row.getValue("created_at").jsonPrimitive.isString)
        assertEquals(131072, row.getValue("max_input_tokens").jsonPrimitive.content.toInt())
        assertEquals(askedBefore, asked.size, "the legacy head's list is the published catalog, never the provider")
    }

    protected fun assertGrantAndUsage() {
        val limited = serve("key", "create", "--person", "limited@example.com")
        serve("person", "set", "limited@example.com", "--commands", "other")
        val before = asked.size
        val outdated = mapOf("x-splice-client" to "1.0.0")
        for ((path, body) in listOf("models" to null, "models/team-model" to null, "chat/completions" to CHAT)) {
            val denied = http.send(request(path, body, limited, outdated), HttpResponse.BodyHandlers.ofString())
            assertEquals(403, denied.statusCode(), denied.body())
            val error = Json.parseToJsonElement(denied.body()).jsonObject.getValue("error").jsonObject
            assertTrue("box" in error.getValue("message").toString(), denied.body())
        }
        assertEquals(before, asked.size, "denied requests never reach the provider")

        serve("person", "set", "limited@example.com", "--commands", "box", "--tpm", "7")
        val oldClient = request("chat/completions", CHAT, limited, outdated)
        val notice = http.send(oldClient, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, notice.statusCode(), notice.body())
        assertTrue("splice upgrade" in notice.body(), notice.body())
        assertEquals(before, asked.size, "an upgrade notice never reaches the provider")
        val lookup = request("models/team-model?view=detail", null, limited)
        val looked = http.send(lookup, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, looked.statusCode(), looked.body())
        assertEquals(listed().getValue("data").jsonArray.single(), Json.parseToJsonElement(looked.body()))
        assertEquals(before, asked.size, "a lookup is the door's catalog and reaches no provider")

        val completion = """{"model":"team-model","stream":true,"messages":[{"role":"user","content":"hi"}]}"""
        val streamed = http.send(request("chat/completions", completion, limited), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, streamed.statusCode(), streamed.body())
        assertEquals(listOf(WORD, DONE), streamed.body().lines().filter { it.startsWith("data:") })
        val capped = http.send(request("chat/completions", CHAT, limited), HttpResponse.BodyHandlers.ofString())
        assertEquals(429, capped.statusCode(), capped.body())
        assertTrue(capped.headers().firstValue("retry-after").isPresent)
    }

    protected fun assertProviderBodyBound() {
        val before = asked.size
        val large = """{"model":"team-model","messages":[{"role":"user","content":"${"x".repeat(512)}"}]}"""
        val refused = http.send(request("chat/completions", large), HttpResponse.BodyHandlers.ofString())
        assertEquals(413, refused.statusCode(), refused.body())
        assertEquals(before, asked.size, "the provider never receives a request that exceeds its configured bound")
    }

    protected fun assertProviderBudget() {
        val billed = serve("key", "create", "--person", "billed@example.com")
        serve("budget", "set", "--person", "billed@example.com", "--daily-usd", "1", "--action", "block")
        val answer = http.send(request("chat/completions", CHAT, billed), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode(), answer.body())
        val next = http.send(request("chat/completions", CHAT, billed), HttpResponse.BodyHandlers.ofString())
        assertEquals(400, next.statusCode(), next.body())
        assertTrue("daily budget" in next.body(), next.body())
    }
}

class DirectServerOpenAiDaemonTest : ServerOpenAiDaemonTest() {
    override val route = Route.DIRECT

    @Test
    fun `a head free provider checks grants before notices and meters its native stream`() = assertGrantAndUsage()

    @Test
    fun `a head free provider bills its own model rates`() = assertProviderBudget()

    @Test
    fun `a head free provider enforces its own request size bound`() = assertProviderBodyBound()
}

class PooledServerOpenAiDaemonTest : ServerOpenAiDaemonTest() {
    override val route = Route.POOLED

    @Test
    fun `a pool without base_url applies the same grants and caps`() = assertGrantAndUsage()
}

private const val BOX_KEY = "box-key-never-a-persons"
private const val MODELS = """{"object":"list","data":[{"id":"team-model","object":"model","owned_by":"box"},""" +
    """{"id":"hidden-model","object":"model","owned_by":"box"}]}"""
private const val COMPLETION =
    """{"choices":[{"index":0,"message":{"role":"assistant","content":"from the box"}}],"usage":{"prompt_tokens":7}}"""
private const val CHAT = """{"model":"team-model","messages":[{"role":"user","content":"hi"}]}"""
private const val WORD = """data: {"choices":[{"index":0,"delta":{"content":"hi"}}]}"""
private const val USAGE = """data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":1}}"""
private const val DONE = "data: [DONE]"
