// One OpenAI Responses head in front of an HTTP upstream that answers every turn with the text a test gives it, and
// keeps the request it was sent.
package splice.provider.openai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesQuirks
import splice.head.HeadServer
import splice.head.awaitListening
import splice.head.headDeps
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.credentials.ApiKeyAuthProvider
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

private const val OK = 200
private const val MODEL = "gpt-5-pro"

internal class ResponsesHeadRig(tmp: Path, quirks: ResponsesQuirks = OpenAiQuirks().defaultQuirks()) {
    @Volatile
    private var answer = "ok"
    private val received = CopyOnWriteArrayList<JsonObject>()
    private val upstream: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> serve(exchange) }
        start()
    }
    private val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
    private val head = HeadServer(
        provider = OpenAiResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "openai", label = "openai"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-openai--",
                    models = listOf(ModelEntry(MODEL, "GPT-5 Pro", contextWindow = 400_000)),
                    defaultContextWindow = 400_000,
                ),
                pinnedModel = MODEL,
                auth = ApiKeyAuthProvider("OPENAI_API_KEY", envReader = { "sk-openai-key-abcdef" }),
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            quirks = quirks,
        ),
        listenPort = 0,
        deps = headDeps(tmp),
    )

    /** The body the upstream was sent last. */
    val sent: JsonObject get() = received.last()

    suspend fun start() {
        head.start()
        awaitListening(head.port)
    }

    suspend fun stop() {
        head.stop()
        client.close()
        upstream.stop(0)
    }

    /** What the client receives for a request made of [fields], the upstream answering it with [answer]. */
    suspend fun turn(fields: String, answer: String = "ok"): String {
        this.answer = answer
        return client.post("http://127.0.0.1:${head.port}/v1/messages") {
            header("Content-Type", "application/json")
            setBody("""{"model":"claude-openai--$MODEL","stream":true,"max_tokens":64,$fields}""")
        }.bodyAsText()
    }

    private fun serve(exchange: HttpExchange) {
        received += Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
        val events = listOf(
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"message"}}""",
            """{"type":"response.output_text.delta","output_index":0,"delta":${JsonPrimitive(answer)}}""",
            """{"type":"response.output_item.done","output_index":0}""",
            """{"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[],""" +
                """"usage":{"input_tokens":1,"output_tokens":1}}}""",
        )
        val bytes = events.joinToString("") { "data: $it\n\n" }.toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(OK, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
