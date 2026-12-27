// NEW: V4-174 — the full trace, proven through the REAL HeadServer against a recording upstream:
// the attempt record's body is compared BYTE FOR BYTE with what the upstream received, the turn
// record's client body with what the client posted, and what was streamed back with the frames the
// client actually read. The two credentials in play — the client's bearer on the way in, the
// head's API key on the way out — must appear NOWHERE in the file, which is the claim "headers
// redacted" actually makes. A head built without a trace writes nothing at all: no directory.
package splice.head

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.client.LAUNCH_PROOF_HEADER
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.head.trace.body.TraceBodies
import splice.storage.ActivityDays
import splice.storage.io.AsyncFileIo
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

private const val MGMT_KEY = "mgmt-key-for-the-trace-test"
private const val UPSTREAM_SECRET = "splice-held-upstream-secret"

// why: the held writer sleeps five seconds from its start, and the test waits for it to end only after both turns. A
// wait of five seconds from there raced the sleep: on a Mac a five-second sleep can end later than two fast turns
// take, and the wait ran out first (7981ecd0b's pre-push). The wait is the cleanup, so it outlasts the sleep with room.
private const val HELD_WRITER_END_S = 30L

/** An Anthropic-shaped upstream that records every request BODY, append-only. */
private class TraceRecordingUpstream {
    val bodies = CopyOnWriteArrayList<String>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    fun start() {
        server.createContext("/v1/messages") { ex: HttpExchange ->
            bodies += ex.requestBody.readAllBytes().decodeToString()
            val body = SSE_ANSWER.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.responseHeaders.add("x-request-id", "upstream-req-1")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    fun stop() = server.stop(0)
}

private val SSE_ANSWER = buildString {
    append("event: message_start\ndata: {\"type\":\"message_start\",")
    append("\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n")
    append("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,")
    append("\"content_block\":{\"type\":\"text\"}}\n\n")
    append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,")
    append("\"delta\":{\"type\":\"text_delta\",\"text\":\"traced\"}}\n\n")
    append("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
    append("event: message_delta\ndata: {\"type\":\"message_delta\",")
    append("\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}\n\n")
    append("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
}

private class TraceTestApiKeyAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.ApiKey(UPSTREAM_SECRET, "x-api-key", "")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadTraceTest {

    private val upstream = TraceRecordingUpstream()
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var tmp: Path
    private val heads = mutableListOf<HeadServer>()

    private val catalog = ModelCatalog(
        discoveryPrefix = "claude-splice--",
        models = listOf(ModelEntry("claude-fable-5", "Claude Fable 5", contextWindow = 200_000)),
        defaultContextWindow = 200_000,
    )

    /** Each head's trace directory, by the port it bound: the directory is chosen before the head
     *  starts, and the port (0, so the OS assigns one with no lease-then-bind window) is known only
     *  after. */
    private val traceDirs = mutableMapOf<Int, Path>()

    private fun traceDir(port: Int): Path = traceDirs.getValue(port)

    private fun startHead(traced: Boolean): Int {
        val id = heads.size
        val dir = tmp.resolve("trace-$id")
        val provider = PassthroughProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "anthropic", label = "claude-splice"),
                catalog = catalog,
                pinnedModel = "claude-fable-5",
                auth = TraceTestApiKeyAuth(),
                locations = ProviderLocations(baseUrl = upstream.baseUrl),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
            ),
            quirks = PassthroughQuirks(providerTag = "claude-splice"),
        )
        val trace = if (traced) {
            splice.head.syntheticTraceStore(ActivityDays(dir, "anthropic", 7, ownerOnly = true), "anthropic", 1 shl 20)
        } else {
            null
        }
        val head = HeadServer(
            provider = provider,
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000),
                gate = InflightGate(maxInflight = { 4 }, maxQueued = { 4 }),
                log = {},
            ).copy(
                tokens = HeadDeps.HeadTokens(turnKey = { MGMT_KEY }, managementKey = { "test-operator-token" }),
                stores = headStores(tmp, suffix = "-$id", trace = trace),
            ),
        )
        runBlocking { head.start() }
        heads += head
        traceDirs[head.port] = dir
        return head.port
    }

    @BeforeAll
    fun setUp(@TempDir tempDir: Path) {
        tmp = tempDir
        upstream.start()
    }

    @AfterAll
    fun tearDown() {
        runBlocking { heads.forEach { it.stop() } }
        upstream.stop()
        client.close()
    }

    private fun turn(port: Int, body: String, session: String = "sess-trace-1"): Pair<HttpStatusCode, String> =
        runBlocking {
            val response = client.post("http://127.0.0.1:$port/v1/messages") {
                header("Authorization", "Bearer $MGMT_KEY")
                // as a session splice launched sends it: the turn key, in a header whose name says nothing
                header(LAUNCH_PROOF_HEADER, MGMT_KEY)
                header("Content-Type", "application/json")
                header("x-claude-code-session-id", session)
                setBody(body)
            }
            response.status to response.bodyAsText()
        }

    private fun records(port: Int): List<JsonObject> {
        assertTrue(AsyncFileIo.drain(), "the file lane drained")
        val files = Files.list(traceDir(port)).use { it.toList() }.filter { it.toString().endsWith(".jsonl") }
        val file = files.single()
        val bodies = TraceBodies()
        return Files.readAllLines(file).map { bodies.hydrate(json.parseToJsonElement(it).jsonObject, file) }
    }

    private fun JsonObject.at(vararg path: String): String? =
        path.dropLast(1).fold(this) { node, key -> node.getValue(key).jsonObject }[path.last()]?.jsonPrimitive?.content

    @Test
    fun `a traced turn - the upstream body byte for byte, the client body, the frames, no credential`() {
        val port = startHead(traced = true)
        val before = upstream.bodies.size
        val posted = """{"model":"claude-splice--claude-fable-5","max_tokens":16,""" +
            """"system":"house rules","messages":[{"role":"user","content":"trace me"}],"stream":true}"""

        val (status, streamed) = turn(port, posted)

        assertEquals(HttpStatusCode.OK, status)
        assertEquals(before + 1, upstream.bodies.size, "one turn, one upstream request")
        val (attempt, turn) = records(port)
        assertEquals("attempt", attempt.at("kind"))
        assertEquals(upstream.bodies[before], attempt.at("request", "body"), "what the upstream received")
        assertEquals("[redacted]", attempt.at("request", "headers", "x-api-key"))
        assertEquals("200", attempt.at("response", "status"))
        assertEquals("upstream-req-1", attempt.at("response", "headers", "x-request-id"))
        assertEquals(SSE_ANSWER, attempt.at("response", "text"), "the raw response text, whole")
        assertEquals("turn", turn.at("kind"))
        assertEquals(attempt.at("turn"), turn.at("turn"), "one id across the turn's records")
        assertEquals("sess-trace-1", turn.at("session"))
        assertEquals("claude-fable-5", turn.at("model"))
        assertEquals(posted, turn.at("client", "body"), "what the client posted")
        assertEquals("POST", turn.at("client", "method"))
        assertEquals("/v1/messages", turn.at("client", "path"))
        assertEquals("[redacted]", turn.at("client", "headers", "Authorization"))
        assertEquals("[redacted]", turn.at("client", "headers", LAUNCH_PROOF_HEADER))
        assertEquals(streamed, turn.at("answer", "body"), "what the client read, frame for frame")
        assertEquals("ok", turn.at("outcome"))
        assertEquals("1", turn.at("rounds"))
        assertEquals("1", turn.at("attempts"))
        assertTrue(turn.getValue("perf").jsonObject.getValue("marks").jsonObject.containsKey("total"))

        Files.list(traceDir(port)).use { it.toList() }.forEach { dayFile ->
            val bytes = Files.readAllBytes(dayFile).decodeToString()
            assertFalse(bytes.contains(MGMT_KEY), "the client's bearer is not on disk: $dayFile")
            assertFalse(bytes.contains(UPSTREAM_SECRET), "the head's API key is not on disk: $dayFile")
        }
    }

    @Test
    fun `a held writer delays neither final frames nor the next POST`() {
        val port = startHead(traced = true)
        val held = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val released = CountDownLatch(1)
        assertTrue(AsyncFileIo.drain())
        assertTrue(
            AsyncFileIo.submit {
                held.countDown()
                try {
                    letGo.await(HELD_WRITER_END_S, TimeUnit.SECONDS)
                } finally {
                    released.countDown()
                }
            },
        )
        assertTrue(held.await(5, TimeUnit.SECONDS))
        val posted =
            """{"model":"claude-splice--claude-fable-5","max_tokens":16,""" +
                """"messages":[{"role":"user","content":"synthetic held writer"}],"stream":true}"""
        val before = upstream.bodies.size
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(2)) {
                repeat(2) {
                    val (status, streamed) = turn(port, posted, "synthetic-held-session")
                    assertEquals(HttpStatusCode.OK, status)
                    assertTrue(streamed.contains("message_stop"), "the complete final frames arrived")
                }
                assertEquals(before + 2, upstream.bodies.size, "both POSTs reached the actual loopback upstream")
                assertEquals(1L, released.count, "the writer remained gated throughout both responses")
            }
        } finally {
            letGo.countDown()
            assertTrue(released.await(HELD_WRITER_END_S, TimeUnit.SECONDS), "the held writer ends")
            assertTrue(AsyncFileIo.drain())
        }
        assertEquals(4, records(port).size, "both deferred traces were actually written")
    }

    @Test
    fun `a head without a trace writes nothing - no directory exists`() {
        val port = startHead(traced = false)

        val body = """{"model":"claude-splice--claude-fable-5","max_tokens":16,""" +
            """"messages":[{"role":"user","content":"untraced"}],"stream":true}"""
        assertEquals(HttpStatusCode.OK, turn(port, body).first)

        assertTrue(AsyncFileIo.drain(), "the file lane drained")
        assertFalse(Files.exists(traceDir(port)), "no trace directory for a head that did not opt in")
    }
}
