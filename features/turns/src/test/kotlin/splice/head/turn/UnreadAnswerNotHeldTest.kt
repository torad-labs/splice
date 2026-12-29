// A non-stream turn that outlives its client keeps its answer for the client's re-send. One that is cut after its answer
// ended, but before splice read the answer, has nothing to keep: its re-send must go to the provider again, not find an
// empty hold that refuses it for as long as a kept answer lives.
package splice.head.turn

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.TestResponsesProvider
import splice.head.headDeps
import splice.head.scripted.ClientReader
import splice.head.scripted.ClientRequest
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

private const val MODEL = "synthetic-model"

/** How often the test looks at the head's log again, and how many looks make twenty seconds. */
private const val LOOK_AGAIN_MS = 10L
private const val MAX_LOOKS = 2_000

private val ANSWER = listOf(
    """{"type":"response.created","response":{"id":"resp_1","status":"in_progress","output":[]}}""",
    """{"type":"response.output_item.added","output_index":0,"item":{"type":"message"}}""",
    """{"type":"response.output_text.delta","output_index":0,"delta":"an answer"}""",
    """{"type":"response.output_item.done","output_index":0}""",
    """{"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[],""" +
        """"usage":{"input_tokens":12,"output_tokens":5}}}""",
).joinToString("") { "data: $it\n\n" }

private object UnreadAnswerAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("synthetic-token")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
}

class UnreadAnswerNotHeldTest {
    private val asked = AtomicInteger()
    private val firstAnswer = CountDownLatch(1)
    private val secondAsked = CountDownLatch(1)

    /** Answers every request, the first only once [firstAnswer] opens. */
    private val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            when (asked.incrementAndGet()) {
                1 -> firstAnswer.await()
                2 -> secondAsked.countDown()
            }
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(ANSWER.toByteArray()) }
        }
        start()
    }

    private val lines = CopyOnWriteArrayList<String>()
    private val movedOn = AtomicBoolean()

    @Test
    fun `a turn cut before its answer was read leaves its re-send to the provider`(@TempDir tmp: Path) = runBlocking {
        lateinit var client: ClientReader
        // The head writes a turn's line as its answer ends. The session moves on at that moment, which cuts the turn
        // whose client is gone: the provider hears the new request only once the cut is made.
        val head = head(tmp) { line ->
            lines += line
            if (" ok out=" in line && movedOn.compareAndSet(false, true)) {
                client.open(request("the next message"))
                secondAsked.await(20, TimeUnit.SECONDS)
            }
        }
        head.start()
        client = ClientReader(head.port, "claude-synthetic--$MODEL")
        try {
            val first = client.open(request("the first message"))
            awaitTrue("the provider never heard the first request") { asked.get() == 1 }
            first.hangUp()
            awaitTrue("the head never saw the client leave") { lines.any { "client left mid-turn" in it } }
            firstAnswer.countDown()
            awaitTrue("the turn never ended") {
                lines.any { "detached non-stream turn finished" in it || "detached non-stream turn ended" in it }
            }
            assertTrue(lines.any { "ending superseded detached" in it }, "the turn was cut: $lines")

            val resent = client.send(request("the first message"))

            assertEquals(200, resent.status, resent.describe())
            assertTrue("an answer" in resent.body, resent.describe())
            assertEquals(3, asked.get(), "the re-send is the provider's third request")
        } finally {
            firstAnswer.countDown()
            client.close()
            head.stop()
            upstream.stop(0)
        }
    }

    /** One session's non-stream turn. It carries a tool: a request with none is a question beside the session. */
    private fun request(text: String) = ClientRequest(
        text = text,
        stream = false,
        session = "moving-session",
        extra = buildJsonObject {
            put("tools", Json.parseToJsonElement("""[{"name":"get_thing","input_schema":{"type":"object"}}]"""))
        },
    )

    private suspend fun awaitTrue(failure: String, check: () -> Boolean) {
        repeat(MAX_LOOKS) {
            if (check()) return
            delay(LOOK_AGAIN_MS)
        }
        assertTrue(check(), "$failure: $lines")
    }

    private fun head(tmp: Path, log: LogSink): HeadServer = HeadServer(
        provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "synthetic", label = "Synthetic"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-synthetic--",
                    models = listOf(ModelEntry(MODEL, "Synthetic", contextWindow = 272_000)),
                    defaultContextWindow = 272_000,
                ),
                pinnedModel = MODEL,
                auth = UnreadAnswerAuth,
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
                watchdog = WatchdogBudget(60.seconds, 60.seconds, 120.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        ),
        listenPort = 0,
        deps = headDeps(tmp, log = log),
    )
}
