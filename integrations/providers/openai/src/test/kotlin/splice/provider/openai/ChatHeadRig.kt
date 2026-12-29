// A head on OpenAiChatProvider as Claude Code meets it, over real HTTP on loopback: a Messages request goes to the
// head, the head asks a scripted Chat Completions server, and a test reads what the client got back and what the
// server was asked.
package splice.provider.openai

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ReasoningDisplayNow
import splice.core.turn.WatchdogBudget
import splice.dialect.chat.ChatQuirks
import splice.dialect.chat.OpenAiChatProvider
import splice.dialect.chat.SlotAffinity
import splice.head.HeadServer
import splice.head.awaitListening
import splice.head.headDeps
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.credentials.ApiKeyAuthProvider
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

internal class ChatHeadRig(
    tmp: Path,
    display: ReasoningDisplayNow = ReasoningDisplayNow { ReasoningDisplay.TEXT },
    affinity: SlotAffinity? = null,
) : AutoCloseable {
    /** The data of each frame the server streams as its answer; `[DONE]` follows them. */
    @Volatile var frames: List<String> = listOf(STOP_FRAME)

    /** Every request the server was asked, in order. */
    val asked = CopyOnWriteArrayList<JsonObject>()

    private val upstream: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server ->
        server.createContext("/") { exchange ->
            asked += Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
            val body = (frames + "[DONE]").joinToString("") { "data: $it\n\n" }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(HTTP_OK, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }
    private val head = HeadServer(
        provider = OpenAiChatProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "openrouter", label = "openrouter"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-openrouter--",
                    models = listOf(ModelEntry("meta/llama-4", "Llama 4", contextWindow = 128_000)),
                    defaultContextWindow = 128_000,
                ),
                pinnedModel = "meta/llama-4",
                auth = ApiKeyAuthProvider("OPENROUTER_API_KEY", envReader = { "or-key-123456" }),
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
            ),
            quirks = ChatQuirks(providerTag = "openrouter"),
            display = display,
            affinity = affinity,
        ),
        listenPort = 0,
        deps = headDeps(tmp),
    )
    private val http = HttpClient.newHttpClient()

    init {
        runBlocking { head.start() }
        awaitListening(head.port)
    }

    /** One streamed turn of [session], asked with [messages] and the rest of a Messages body in [more]: the status
     *  the client got and the events of its stream. */
    fun turn(messages: String, session: String = "sess-1", more: String = ""): Reply {
        val body = """{"model":"claude-openrouter--meta/llama-4","stream":true,"max_tokens":64,""" +
            """$more"messages":$messages}"""
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${head.port}/v1/messages"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer test-inference-token")
            .header("x-claude-code-session-id", session)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val answer = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Reply(answer.statusCode(), answer.body())
    }

    override fun close() {
        runBlocking { head.stop() }
        upstream.stop(0)
    }

    /** What the client got: its [status] and the [body] as sent. */
    class Reply(val status: Int, val body: String) {
        /** The data of each event of the stream, in order. */
        val events: List<JsonObject> = body.lineSequence().filter { it.startsWith("data: {") }
            .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }.toList()

        /** The events of one `type`. */
        fun events(type: String): List<JsonObject> =
            events.filter { it["type"].toString() == "\"$type\"" }
    }
}

internal const val USER_TURN = """[{"role":"user","content":"hi"}]"""
internal const val BILL = """"usage":{"prompt_tokens":1,"completion_tokens":1}"""
internal const val STOP_FRAME = """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}],$BILL}"""
private const val HTTP_OK = 200
