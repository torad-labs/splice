// NEW: a real head that saves a trace, over a local upstream that answers every request with one reply.
package splice.head.trace

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.auth.RefreshableAuthProvider
import splice.core.memory.HeapBudget
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.SignedInAuth
import splice.head.TestResponsesProvider
import splice.head.headDeps
import splice.head.headStores
import splice.head.syntheticHeapBudget
import splice.head.wire.TraceStore
import splice.storage.ActivityDays
import splice.storage.DayBodyBudget
import splice.storage.io.AsyncFileIo
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.Waiter
import splice.upstream.transport.RetryPacing
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** The head's name, which its trace's day files begin with. */
internal const val TRACED_HEAD = "openai"

/** The UTC day [TracedHead] serves its turns on, as a day file names it. */
internal const val TRACED_DAY = "2026-09-18"

/** Sep 18, 2026, 10:00 UTC. */
private val TRACED_AT = WallClock { 1_789_725_600_000L }

/** Serves turns over an upstream that answers [status] and [body], and saves them under [tmp]'s `trace`. */
internal class TracedHead(
    tmp: Path,
    status: Int,
    body: String,
    heap: HeapBudget = syntheticHeapBudget(),
    maxBodyChars: Int = 4_096,
    login: RefreshableAuthProvider = SignedInAuth(),
    log: LogSink = LogSink { },
) {
    private val trace = TraceStore(
        ActivityDays(tmp.resolve("trace"), TRACED_HEAD, 7, TRACED_AT, ownerOnly = true),
        TRACED_HEAD,
        maxBodyChars,
        TRACED_AT,
        heap = heap,
        bodyBudget = DayBodyBudget(minFreeBytes = 0, clock = TRACED_AT),
    )
    private val upstream: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
    private val head = HeadServer(
        provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = TRACED_HEAD, label = TRACED_HEAD),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-openai--",
                    models = listOf(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000)),
                    defaultContextWindow = 272_000,
                ),
                pinnedModel = "gpt-5.6-sol",
                auth = login,
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
                watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        ),
        listenPort = 0,
        deps = headDeps(
            tmp = tmp,
            upstream = UpstreamClient(totalTimeoutMs = 30_000, pacing = RetryPacing(waiter = Waiter { })),
            log = log,
        ).copy(stores = headStores(tmp, trace = trace)),
    )

    /** The answer to one turn, with everything the turn saved on disk. */
    suspend fun turn(): String {
        head.start()
        try {
            return client.post("http://127.0.0.1:${head.port}/v1/messages") {
                header("Content-Type", "application/json")
                setBody(
                    """{"model":"claude-openai--gpt-5.6-sol","stream":true,"max_tokens":64,
                        "messages":[{"role":"user","content":"go"}]}""",
                )
            }.bodyAsText()
        } finally {
            head.stop()
            client.close()
            upstream.stop(0)
            assertTrue(AsyncFileIo.drain())
        }
    }
}
