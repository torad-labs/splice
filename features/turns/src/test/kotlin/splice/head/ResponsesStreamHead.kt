// NEW: a real HeadServer in front of a real HTTP Responses upstream whose event stream each test writes itself, for
// the bodies of a round that no MockChatGptUpstream scenario sends.
package splice.head

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesQuirks
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.io.IOException
import java.io.Writer
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

/** Writes one answer's events, given how many requests came before this one. */
internal fun interface AnswerEvents {
    fun write(to: ResponsesEvents, before: Int)
}

/** The upstream's side of one answer. */
internal class ResponsesEvents(private val out: Writer) {
    fun event(json: String) {
        out.write("data: $json\n\n")
        out.flush()
    }
}

private class StreamHeadAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-stream", "acct-stream")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

/** The head and its upstream. [close] stops both. */
internal class ResponsesStreamHead(
    private val tmp: Path,
    quirks: ResponsesQuirks,
    private val answer: AnswerEvents,
) : AutoCloseable {

    /** Every request body the upstream received, in order. */
    val received = CopyOnWriteArrayList<JsonObject>()

    /** The head's own log lines, and each answer it hung up on. */
    val logs = CopyOnWriteArrayList<String>()

    private val threads = Executors.newCachedThreadPool()
    private val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { stream(it) }
        start()
    }
    private val client = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 120_000 }
        defaultRequest { bearerAuth("test-inference-token") }
    }
    private val head = HeadServer(
        provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "codex", label = "claudex"),
                catalog = solCatalog(),
                pinnedModel = "gpt-5.6-sol",
                auth = StreamHeadAuth(),
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            quirks = quirks,
        ),
        listenPort = 0,
        deps = headDeps(tmp = tmp, log = { logs.add(it) }),
    )

    init {
        runBlocking { head.start() }
        awaitListening(head.port)
    }

    /** What the client reads for one turn that offers [tools]. */
    suspend fun turn(tools: String = "[]"): String = client.post("http://127.0.0.1:${head.port}/v1/messages") {
        header("Content-Type", "application/json")
        header("x-claude-code-session-id", "sess-stream")
        setBody(
            """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,"tools":$tools,""" +
                """"messages":[{"role":"user","content":"go"}]}""",
        )
    }.bodyAsText()

    /** The perf row of the turn that ended, once it has landed. */
    fun perfRow(): String? = awaitPerfRow(tmp.resolve("perf.jsonl")) { "\"outcome\"" in it }

    private fun stream(exchange: HttpExchange) {
        val before = received.size
        received += Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        try {
            exchange.responseBody.bufferedWriter().use { answer.write(ResponsesEvents(it), before) }
        } catch (hungUp: IOException) {
            // A cut round hangs up on its answer.
            logs.add("[upstream] answer ${before + 1} was hung up on: ${hungUp.message}")
        } finally {
            exchange.close()
        }
    }

    override fun close() {
        runBlocking { head.stop() }
        client.close()
        upstream.stop(0)
        threads.shutdownNow()
    }
}
