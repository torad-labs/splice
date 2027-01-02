// A thread's title at the gateway, on a real daemon with a scripted ChatGPT backend behind it. The ChatGPT app
// titles a new thread with a request of its own for a small model it names itself, which the gateway serves under no
// name here:
// - The title is answered by the model the thread is using, the request otherwise as the app sent it.
// - A title that reaches the gateway ahead of its thread's first turn, as the app's does, waits for that turn.
// - A title whose installation has sent no turn is answered by the first model the app is listed.
// - Anything that is not a title is still refused by name for a model nobody serves.
//
// The two requests are the ones the ChatGPT app 26.1218 (Codex 0.180) sent on Jan 2, 2027, cut down to their shape.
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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.desktop.chatgpt.ChatGptKey
import splice.head.awaitListening
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal class GatewayThreadTitleTest {
    private val json = Json { ignoreUnknownKeys = true }

    @TempDir
    lateinit var tmp: Path

    private val backend = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    /** Each Responses request the backend received. */
    private val received = CopyOnWriteArrayList<JsonObject>()
    private val client = HttpClient(CIO)
    private lateinit var daemon: Daemon
    private lateinit var key: String
    private lateinit var base: String

    /** The two models the gateway lists the app, by the name each is shown under. */
    private lateinit var listed: Map<String, String>

    @BeforeEach
    fun start() {
        backend.createContext("/") { exchange ->
            val listing = exchange.requestURI.path.endsWith("/models")
            val sent = exchange.requestBody.readBytes().decodeToString()
            if (exchange.requestURI.path.endsWith("/responses")) received += json.parseToJsonElement(sent).jsonObject
            val body = (if (listing) BACKEND_LIST else ANSWER).toByteArray()
            exchange.responseHeaders.add("Content-Type", if (listing) "application/json" else "text/event-stream")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        backend.start()
        val controlPort = TestPorts.reserve()
        val codexPort = TestPorts.reserve()
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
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
        key = ChatGptKey(statePaths.chatgptKeyFile) {}.get()
        listed = runBlocking {
            withTimeout(SETTLES) {
                var shown = shown()
                while (shown.size < 2) {
                    delay(POLL)
                    shown = shown()
                }
                shown
            }
        }
    }

    @AfterEach
    fun stop() {
        runBlocking { daemon.stop() }
        backend.stop(0)
        client.close()
    }

    @Test
    fun `a title is answered by the model its thread is using, the request otherwise as the app sent it`() =
        runBlocking {
            val thread = listed.getValue("GPT-6.3 Astra")
            assertEquals(200, responses(turn(thread, INSTALLATION, STARTED)).status.value)

            val asked = title(INSTALLATION, STARTED + TITLE_AFTER_MS)
            val answered = responses(asked)

            assertEquals(200, answered.status.value, answered.bodyAsText())
            assertEquals(ANSWER, answered.bodyAsText())
            val sent = received.last()
            assertEquals("gpt-6.3-astra", sent.str("model"), "the thread's model, under the id its backend runs it as")
            assertEquals(JsonObject(asked - "model"), JsonObject(sent - "model"), "every other field is the app's own")
        }

    @Test
    fun `a title that arrives ahead of its thread's first turn waits for it`() = runBlocking {
        val thread = listed.getValue("GPT-6.3 Astra")

        val titled = async { responses(title(INSTALLATION, STARTED + TITLE_AFTER_MS)) }
        delay(TURN_ARRIVES_AFTER)
        assertEquals(200, responses(turn(thread, INSTALLATION, STARTED)).status.value)

        assertEquals(200, titled.await().status.value)
        val title = received.single { "text" in it }
        assertEquals("gpt-6.3-astra", title.str("model"), "the model of the thread it titles, not the first listed")
    }

    @Test
    fun `a title whose installation has sent no turn is answered by the first model listed`() = runBlocking {
        val other = turn(listed.getValue("GPT-6.3 Astra"), "another-installation", STARTED)
        assertEquals(200, responses(other).status.value)

        val answered = responses(title(INSTALLATION, STARTED + TITLE_AFTER_MS))

        assertEquals(200, answered.status.value, answered.bodyAsText())
        val first = listed.keys.first()
        assertEquals(BACKEND_IDS.getValue(first), received.last().str("model"), "a new thread starts on $first")
    }

    @Test
    fun `a request that is no title is still refused by name for a model nobody serves`() = runBlocking {
        assertEquals(200, responses(turn(listed.getValue("GPT-6.3 Astra"), INSTALLATION, STARTED)).status.value)
        val before = received.size

        val composer = responses(turn(TITLE_MODEL, INSTALLATION, STARTED + TITLE_AFTER_MS))
        val bare = responses(JsonObject(title(INSTALLATION, STARTED) - "client_metadata"), metadata = false)

        for (response in listOf(composer, bare)) {
            val body = response.bodyAsText()
            assertEquals(400, response.status.value, body)
            val message = json.parseToJsonElement(body).jsonObject.getValue("error").jsonObject.str("message")
            assertTrue("model \"$TITLE_MODEL\" is not served by the Splice gateway" in message, message)
        }
        assertEquals(before, received.size, "nothing is sent on for a model nobody serves")
    }

    /** The models the gateway's list shows the app: the id each is asked for by, under its name, in list order. */
    private suspend fun shown(): Map<String, String> {
        val response = client.get("$base/gateway/v1/models?client_version=0.180.0") {
            header("Authorization", "Bearer $key")
        }
        assertEquals(200, response.status.value)
        return json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("models").jsonArray
            .map { it.jsonObject }.filter { it.str("visibility") == "list" }
            .associate { it.str("display_name") to it.str("slug") }
    }

    /** [body] sent as the app sends a request: its turn metadata in a header too, unless [metadata] is false. */
    private suspend fun responses(body: JsonObject, metadata: Boolean = true): HttpResponse =
        client.post("$base/gateway/v1/responses") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            header("originator", "Codex Desktop")
            if (metadata) {
                header(TURN_METADATA, body.getValue("client_metadata").jsonObject.str(TURN_METADATA))
            }
            setBody(body.toString())
        }

    /** A turn of a thread, as the app's composer sends one. */
    private fun turn(model: String, installation: String, startedAtMs: Long): JsonObject = request(
        model,
        metadata(installation, startedAtMs, model, source = "user", trigger = "composer"),
        extra = """"tools":[{"type":"function","name":"exec_command","parameters":{"type":"object"}}],""",
    )

    /** The request the app titles a new thread with: a thread of its own, no tools, and the answer's schema. */
    private fun title(installation: String, startedAtMs: Long): JsonObject = request(
        TITLE_MODEL,
        metadata(installation, startedAtMs, TITLE_MODEL, source = "thread_title", trigger = "thread_title"),
        extra = """"tools":[],"text":{"format":{"type":"json_schema","strict":true,"name":"thread_title",""" +
            """"schema":{"type":"object","properties":{"title":{"type":"string","minLength":1,"maxLength":60},""" +
            """"description":{"type":"string","minLength":1}},"required":["title","description"],""" +
            """"additionalProperties":false}}},""",
    )

    private fun request(model: String, metadata: String, extra: String): JsonObject = json.parseToJsonElement(
        """{"model":"$model","stream":true,"input":[{"type":"message","role":"user","content":[""" +
            """{"type":"input_text","text":"Please run the lab tool."}]}],$extra"tool_choice":"auto",""" +
            """"parallel_tool_calls":true,"reasoning":{"effort":"low"},"store":false,"include":[],""" +
            """"prompt_cache_key":"a-thread","client_metadata":{"originator":"Codex Desktop",""" +
            """"x-codex-installation-id":"installation","$TURN_METADATA":${JsonPrimitive(metadata)}}}""",
    ).jsonObject

    /** Codex's turn metadata, as the app writes it into the header and the body of a request. */
    private fun metadata(installation: String, startedAtMs: Long, model: String, source: String, trigger: String) =
        """{"installation_id":"$installation","session_id":"s","thread_id":"t","turn_id":"u",""" +
            """"request_kind":"turn","thread_source":"$source","turn_trigger":"$trigger",""" +
            """"turn_started_at_unix_ms":$startedAtMs,"model":"$model","reasoning_effort":"low"}"""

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
            [[providers.codex.models]]
            id = "gpt-6.3-astra"
            label = "GPT-6.3 Astra"
            context_window = 400000

            [heads.codex]
            provider = "codex"
            port = $codexPort
            discovery_prefix = "claude-codex--"
            pinned_model = "gpt-6.2-sol"
            claude = { command = "claudex" }
        """.trimIndent()
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}

private val SETTLES = 20.seconds
private val POLL = 100.milliseconds

// The title was seen at the gateway more than a second ahead of the turn it titles; a fifth of that shows the wait.
private val TURN_ARRIVES_AFTER = 300.milliseconds

private const val TURN_METADATA = "x-codex-turn-metadata"
private const val INSTALLATION = "019f0000-aaaa-7bbb-8ccc-0000000000aa"
private const val STARTED = 1_798_871_635_142L

// The app began the title's turn 200 ms after the thread's own.
private const val TITLE_AFTER_MS = 200L

/** The model the app asks a title of, which no provider here serves. */
private const val TITLE_MODEL = "gpt-6-luna"

/** The id the backend runs each listed model as, by the name the gateway shows it under. */
private val BACKEND_IDS = mapOf("GPT-6.2 Sol" to "gpt-6.2-sol", "GPT-6.3 Astra" to "gpt-6.3-astra")

/** The backend's own list, in the shape Codex reads. */
private val BACKEND_LIST = BACKEND_IDS.entries.joinToString(",", """{"models":[""", "]}") { (name, id) ->
    """{"slug":"$id","display_name":"$name","supported_reasoning_levels":[{"effort":"low","description":"Fast"}],""" +
        """"shell_type":"unified_exec","visibility":"list","supported_in_api":true,"priority":1,""" +
        """"support_verbosity":true,"truncation_policy":{"mode":"tokens","limit":10000},""" +
        """"experimental_supported_tools":[],"context_window":400000,"base_instructions":"You are a scripted model."}"""
}

/** A finished answer, as the backend streams one. */
private const val ANSWER = "event: response.completed\n" +
    """data: {"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[],""" +
    """"usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}}""" + "\n\n"
