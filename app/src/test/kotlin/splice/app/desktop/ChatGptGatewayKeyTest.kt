// The ChatGPT app's key at the gateway, on a real daemon with a scripted ChatGPT backend behind it:
// - The key `splice launch chatgpt-desktop` gives the app lists the gateway's models in Codex's shape and sends a
//   Responses request on, on a fresh install where Claude Desktop's own key is still refused.
// - It opens nothing else: the routes Claude Code speaks refuse it by name, and nothing is sent upstream.
// - A key the gateway does not hold is told whose keys it takes, the app's among them.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.HttpRequestBuilder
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.desktop.chatgpt.ChatGptKey
import splice.desktop.record.DesktopKey
import splice.head.awaitListening
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal class ChatGptGatewayKeyTest {
    private val json = Json { ignoreUnknownKeys = true }

    @TempDir
    lateinit var tmp: Path

    private val backend = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    /** The authorization and body of each Responses request the backend received. */
    private val received = CopyOnWriteArrayList<Pair<String, String>>()
    private val client = HttpClient(CIO)
    private lateinit var daemon: Daemon
    private lateinit var statePaths: StatePaths
    private lateinit var base: String

    @BeforeEach
    fun start() {
        backend.createContext("/") { exchange ->
            val listing = exchange.requestURI.path.endsWith("/models")
            val sent = exchange.requestBody.readBytes().decodeToString()
            if (exchange.requestURI.path.endsWith("/responses")) {
                received += exchange.requestHeaders.getFirst("Authorization").orEmpty() to sent
            }
            val type = if (listing) "application/json" else "text/event-stream"
            val body = (if (listing) BACKEND_LIST else ANSWER).toByteArray()
            exchange.responseHeaders.add("Content-Type", type)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        backend.start()
        val controlPort = TestPorts.reserve()
        val codexPort = TestPorts.reserve()
        statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        Files.createDirectories(statePaths.stateDir)
        daemon = Daemon(
            topology = TopologyLoader.parse(daemonToml(controlPort, codexPort)),
            statePaths = statePaths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        runBlocking { daemon.start() }
        awaitListening(controlPort, codexPort)
        base = "http://127.0.0.1:$controlPort"
    }

    @AfterEach
    fun stop() {
        runBlocking { daemon.stop() }
        backend.stop(0)
        client.close()
    }

    @Test
    fun `the app's key lists the gateway's models and sends a request on, where Desktop's is still refused`() =
        runBlocking {
            val key = ChatGptKey(statePaths.chatgptKeyFile) {}.get()

            val shown = withTimeout(SETTLES) {
                var listed = shown(key)
                while (listed.isEmpty()) {
                    delay(POLL)
                    listed = shown(key)
                }
                listed
            }
            val answered = responses(key, shown.single().first)

            assertEquals(listOf("GPT-6.2 Sol"), shown.map { it.second }, "the one model that answers Responses")
            assertEquals(200, answered.status.value, answered.bodyAsText())
            assertEquals(ANSWER, answered.bodyAsText())
            val (authorization, sent) = received.single()
            assertEquals("Bearer codex-tok", authorization, "the login is splice's, never the app's key")
            assertFalse(key in sent)
            val asked = json.parseToJsonElement(sent).jsonObject.getValue("model").jsonPrimitive.content
            assertEquals("gpt-6.2-sol", asked, "the backend is asked for the id it runs the model as")
            // Claude Desktop has not been turned on here, and its key says so; the app does not wait on that switch.
            val desktop = responses(DesktopKey(statePaths.desktopKeyFile) {}.get(), shown.single().first)
            assertEquals(403, desktop.status.value, desktop.bodyAsText())
        }

    @Test
    fun `the app's key opens nothing Claude Code speaks`() = runBlocking {
        val key = ChatGptKey(statePaths.chatgptKeyFile) {}.get()
        val turn = """{"model":"gpt-6.2-sol","max_tokens":8,"messages":[{"role":"user","content":"hi"}]}"""

        val asked = listOf(
            client.post("$base/door/v1/messages") { keyed(key, turn) },
            client.post("$base/door/v1/messages/count_tokens") { keyed(key, turn) },
            client.get("$base/door/v1/models") { header("Authorization", "Bearer $key") },
        )

        for (response in asked) {
            val body = response.bodyAsText()
            assertEquals(400, response.status.value, body)
            val message = json.parseToJsonElement(body).jsonObject.getValue("error").jsonObject.getValue("message")
            assertTrue(
                message.jsonPrimitive.content.startsWith("splice gateway: the ChatGPT app's key opens the gateway's"),
                body,
            )
        }
        assertTrue(received.isEmpty(), "nothing is sent on for a route the key does not open")
    }

    @Test
    fun `a key the gateway does not hold is told whose keys it takes`() = runBlocking {
        val response = responses("splice-chatgpt-not-the-key", "gpt-6.2-sol")

        val body = response.bodyAsText()
        assertEquals(401, response.status.value, body)
        val error = json.parseToJsonElement(body).jsonObject.getValue("error").jsonObject
        assertEquals("invalid_api_key", error.getValue("code").jsonPrimitive.content)
        val message = error.getValue("message").jsonPrimitive.content
        assertTrue("the ChatGPT app's key" in message && "`splice launch chatgpt-desktop`" in message, message)
        assertTrue(received.isEmpty())
    }

    /** The models the gateway's list shows the app, each by its id and its name, in the order it lists them. */
    private suspend fun shown(key: String): List<Pair<String, String>> {
        val response = client.get("$base/gateway/v1/models?client_version=0.180.0") {
            header("Authorization", "Bearer $key")
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return json.parseToJsonElement(body).jsonObject.getValue("models").jsonArray.map { it.jsonObject }
            .filter { it.getValue("visibility").jsonPrimitive.content == "list" }
            .map { it.getValue("slug").jsonPrimitive.content to it.getValue("display_name").jsonPrimitive.content }
    }

    private suspend fun responses(key: String, model: String): HttpResponse =
        client.post("$base/gateway/v1/responses") {
            keyed(
                key,
                """{"model":"$model","stream":true,"store":false,"input":[{"type":"message",""" +
                    """"role":"user","content":[{"type":"input_text","text":"Reply with ok."}]}]}""",
            )
        }

    private fun HttpRequestBuilder.keyed(key: String, body: String) {
        header("Authorization", "Bearer $key")
        header("Content-Type", "application/json")
        setBody(body)
    }

    private fun daemonToml(controlPort: Int, codexPort: Int): String {
        val login = tmp.resolve("codex.json").also {
            Files.writeString(it, """{"tokens":{"access_token":"codex-tok","account_id":"a","refresh_token":"r"}}""")
        }
        return """
            [daemon]
            control_port = $controlPort

            [providers.codex]
            dialect = "openai-responses"
            base_url = "http://127.0.0.1:${backend.address.port}"
            auth = { kind = "chatgpt-oauth", file = "${login.toString().replace("\\", "/")}" }
            quirks = { account_id_header = true, cache_key = "first-message-hash", summary_field = true }
            [[providers.codex.models]]
            id = "gpt-6.2-sol"
            label = "GPT-6.2 Sol"
            context_window = 400000

            [heads.codex]
            provider = "codex"
            port = $codexPort
            discovery_prefix = "claude-codex--"
            pinned_model = "gpt-6.2-sol"
            claude = { command = "claudex" }
        """.trimIndent()
    }
}

private val SETTLES = 20.seconds
private val POLL = 100.milliseconds

/** The backend's own list, in the shape Codex reads. */
private const val BACKEND_LIST = """{"models":[{"slug":"gpt-6.2-sol","display_name":"GPT-6.2 Sol",""" +
    """"supported_reasoning_levels":[{"effort":"low","description":"Fast"}],"shell_type":"unified_exec",""" +
    """"visibility":"list","supported_in_api":true,"priority":1,"support_verbosity":true,""" +
    """"truncation_policy":{"mode":"tokens","limit":10000},"experimental_supported_tools":[],""" +
    """"context_window":400000,"base_instructions":"You are a scripted model."}]}"""

/** A finished answer, as the backend streams one. */
private const val ANSWER = "event: response.completed\n" +
    """data: {"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[],""" +
    """"usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}}""" + "\n\n"
