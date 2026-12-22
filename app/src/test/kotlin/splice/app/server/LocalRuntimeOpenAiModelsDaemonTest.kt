// Server mode's OpenAI route on a real daemon for a local runtime whose list splice does not read (a provider on this
// machine, where model discovery is off unless asked for: llama-server lists the file it loaded, not a model name). The
// route lists the door's catalog, which for such a provider is what splice.toml declares, so an OpenAI client still
// sees the model it is told to use, and a completion on that id reaches the runtime.
package splice.app.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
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
class LocalRuntimeOpenAiModelsDaemonTest {
    private val control = TestPorts.reserve()
    private val listen = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private lateinit var daemon: Daemon
    private lateinit var key: String
    private lateinit var vars: Map<String, String>

    /** The model each completion the runtime got named, as the client sent it. */
    private val named = CopyOnWriteArrayList<String>()

    /** The runtime: it lists the file it loaded and answers any completion with that file's model. */
    private val runtime = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use(::answer) }
        start()
    }

    private fun answer(exchange: HttpExchange) {
        val body = exchange.requestBody.use { String(it.readBytes()) }
        val answer = if (exchange.requestURI.path.endsWith("/models")) {
            LOADED
        } else {
            if (exchange.requestHeaders.getFirst("x-test-request") == "client") {
                named += Json.parseToJsonElement(body).jsonObject.getValue("model").jsonPrimitive.content
            }
            COMPLETION
        }.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, answer.size.toLong())
        exchange.responseBody.write(answer)
    }

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val keyFile = Files.writeString(tmp.resolve("runtime.key"), "runtime-key")
        val toml = """
            [daemon]
            control_port = $control

            [server]
            listen = "127.0.0.1:$listen"
            commands = ["runtime"]

            [providers.runtime]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:${runtime.address.port}/v1"
            local = true
            auth = { kind = "api-key", file = "$keyFile" }
            forward_headers = ["x-test-request"]

            [[providers.runtime.models]]
            id = "boreal-2-27b"
            label = "Boreal 2 27B"
            context_window = 131072
        """.trimIndent() + "\n"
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
        val printed = StringBuilder()
        val made = ServerCommand(TerminalOutput { printed.appendLine(it) }, TerminalOutput { }, EnvReader { vars[it] })
            .run(listOf("key", "create", "--person", "ola@example.com"))
        assertEquals(0, made, printed.toString())
        key = printed.lines().first()
    }

    @AfterAll
    fun tearDown() {
        if (::daemon.isInitialized) runBlocking { daemon.stop() }
        runtime.stop(0)
    }

    private fun request(path: String, body: String? = null): HttpRequest {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen/runtime/v1/$path"))
            .method(if (body == null) "GET" else "POST", publisher)
            .header("Content-Type", "application/json")
            .header("x-test-request", "client")
            .header("Authorization", "Bearer $key")
            .build()
    }

    /** The route's models list once the daemon's door is open and its catalog holds the runtime's model. */
    private fun listed(): JsonObject = runBlocking {
        withTimeout(10_000) {
            var listed: JsonObject? = null
            while (listed == null) {
                val answer = http.send(request("models"), HttpResponse.BodyHandlers.ofString())
                listed = answer.body().takeIf { answer.statusCode() == 200 }
                    ?.let { Json.parseToJsonElement(it).jsonObject }
                    ?.takeIf { it.getValue("data").jsonArray.isNotEmpty() }
                if (listed == null) delay(50.milliseconds)
            }
            checkNotNull(listed)
        }
    }

    @Test
    fun `the declared model is listed, not the file the runtime lists, and a completion on it reaches the runtime`() {
        val rows = listed().getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(listOf("boreal-2-27b"), rows.map { it.getValue("id").jsonPrimitive.content })
        assertEquals("Boreal 2 27B", rows.single().getValue("display_name").jsonPrimitive.content)

        val completed = http.send(request("chat/completions", CHAT), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, completed.statusCode(), completed.body())
        assertEquals(listOf("boreal-2-27b"), named)
    }
}

private const val LOADED = """{"object":"list","data":[{"id":"/models/boreal-2-27b-Q4_K_M.gguf","object":"model"}]}"""
private const val COMPLETION =
    """{"choices":[{"index":0,"message":{"role":"assistant","content":"hi"}}],"usage":{"prompt_tokens":3}}"""
private const val CHAT = """{"model":"boreal-2-27b","messages":[{"role":"user","content":"hi"}]}"""
