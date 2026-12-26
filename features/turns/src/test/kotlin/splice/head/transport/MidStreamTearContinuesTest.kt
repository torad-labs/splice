// NEW: the MID-STREAM TEAR wall (V4-67). A real HeadServer on the Anthropic-passthrough dialect, a
// real upstream socket that DIES mid-response, and every assertion made on the BYTES THE CLIENT
// RECEIVES — never on splice's internal call counts, because the campaign's root-cause lesson is
// that policy-mirroring tests ratified every regression they were written to prevent.
//
// The upstream here is a raw ServerSocket rather than com.sun.net.httpserver, for one reason: only
// raw sockets can express the failure under test. A chunked response cut off before its terminating
// zero-chunk is a TEAR (the reader throws); a clean close is an EOF (the reader returns -1), and
// the EOF half is already walled by the re-anchor tests. An RST (SO_LINGER 0) is a third shape
// again — the SocketException class G5 is allowed to re-issue on.
//
// THE FOUR ARMS, and what each one is for:
//   1. tear AFTER content, head WITH reanchor_prefill -> one coherent message, ONE terminal, the
//      remainder APPENDED. This is the operator's measured failure (2026-09-16, claude-deepseek).
//   2. the SAME tear, head WITHOUT the quirk -> exactly today's ending, an honest error event and
//      no continuation request. NEVER BELOW STATUS QUO is a test, not a promise: muse rejects
//      assistant prefill, so its honest error must survive every change made for deepseek/kimi.
//   3. a tear BEFORE any content frame -> recovers through the post's own fresh re-send inside
//      UpstreamClient, which sits BELOW this seam and must keep its case. The round boundary sees
//      only a tear whose re-sends are spent, so what this arm pins is that the pre-content case
//      recovers there.
//   4. a client that hangs up mid-stream is not a tear: the turn must not manufacture a
//      continuation round for a reader that has gone, and the upstream must see no second POST.
//   5. a tear before content that is no socket error: a chunk stream cut inside a chunk. Until Dec
//      24, 2026 the post re-sent only the socket's own error classes, so this was the case that had
//      no retry of its own, and the one the operator measured. The post asks RetryEngine for it like
//      any other tear now (RetrySteps.torn).
//   6. the same torn chunk stream on the head without the quirk: the re-send is the request
//      VERBATIM, so a vendor that rejects assistant prefill can never be handed one by this path --
//      and the ROW counts it as a retry of the post, never as a re-anchor.
//
// ARMS 1-4 PASSED BEFORE SseRoundDriver.tearOutcome EXISTED, and that is a finding, not an
// accident: the row that opened this work said a post-content tear escapes the re-anchor loop,
// and the run says it does not — the translator's own IOException catch already reports it as a
// truncation carrying its partial (V4-41). Arms 5 and 6 are the half that was genuinely blind.
package splice.head.transport

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.PersistedCause
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.headDeps
import splice.head.headStores
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What one upstream connection does with its turn. */
private enum class Act {
    /** 200, two frames the client can SEE, then the socket dies mid-chunk-stream. */
    TEAR_AFTER_CONTENT,

    /** 200 + message_start (a structural frame, never content), then an RST. */
    RESET_BEFORE_CONTENT,

    /** 200 + message_start, then a torn chunk stream — a tear before content whose exception class
     *  is no socket error. */
    TRUNCATE_BEFORE_CONTENT,

    /** A complete, well-formed answer ending in message_stop. */
    FULL,

    /** Content, then hold the connection open — the arm where the CLIENT is the one that leaves. */
    HOLD_AFTER_CONTENT,

    /** V4-116 (3): real content, then an RST. The tear KIND the census listed as never pinned:
     *  every other post-content shape here dies by a FIN or by a torn chunk, while this one kills
     *  the socket outright, and the reader sees a SocketException rather than an EOF. */
    RESET_AFTER_CONTENT,
}

private const val TEAR_DELIVERY_PAUSE_MS = 250L

/** V4-307: the fake upstream's serve threads, all started with it. A HOLD serve outlives its arm by up to
 *  HOLD_MS while the next arms connect, so eight leave room for that overlap. */
private const val SERVE_THREADS = 8

// More tears than the turn re-sends a torn stream for (RetryEngine's fresh re-sends, failure-handling
// slice 4), so the turn runs that budget out and finishes with the honest failure instead of recovering.
private const val TEARS_PAST_BUDGET = 7
private const val PERF_POLLS = 300
private const val PERF_POLL_MS = 50L

/** The id on the message_start a client read, which the turn's perf row carries as response_message_id (V4-354). */
private val CLIENT_MESSAGE_ID = Regex("\"id\":\"(msg_[^\"]+)\"")

private const val HOLD_MS = 6_000L

/** V4-116: the armed mid-output stall-re-anchor tier the stall arms run under. A reply inside a
 *  few multiples of this can only have come from the tier — the heads' streamIdle is 120_000ms. */
private const val STALL_TIER_MS = 1_000L
private const val SCENARIO_PREFIX = "tear-scenario-"
private val SCENARIO_MARKER = Regex("${SCENARIO_PREFIX}\\d+")

// The perf row is JSON, so the tag is asserted as its own FIELD — and the tag itself comes from
// the one definition in core, never a second spelling here. A test that re-spells the string it
// is pinning cannot catch the string changing.
private const val PERF_CAUSE_FIELD = "\"cause\":\""
private const val QUOTE = "\""

// V4-116 (5): the two evidence fields, asserted by their rendered name so a renamed key cannot
// pass this arm while leaving the operator grepping for a key that no longer exists.
private const val REANCHORS_FIELD = "\"reanchors\":"
private const val FROM_SCRATCH_FIELD = "\"reanchors_from_scratch\":"

/** The re-sends the post made itself, below the round. */
private const val RETRIES_FIELD = "\"retries\":"

/** An Anthropic-shaped upstream that can die mid-response. [acts] is consumed by request index within
 *  the scenario marker carried by that turn, the last entry repeating, so an authorized retry from an
 *  earlier arm cannot consume a later arm's reply. Request BODIES are recorded because what the upstream
 *  RECEIVED is an observation about the wire, not about splice's
 *  internals — it is how "the continuation APPENDED rather than replayed" is checked. */
private class TearingAnthropicUpstream {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"
    private val scenarios = ConcurrentHashMap<String, Scenario>()
    private val scenarioNumbers = AtomicInteger()
    private val connections = AtomicInteger()

    /** The active arm's observations. Each request selects its arm from its own prompt marker, so an
     *  authorized retry that arrives after the next arm starts cannot consume that arm's reply. */
    @Volatile
    private var currentScenario = Scenario(scenarioNumbers.incrementAndGet(), listOf(Act.FULL)).also {
        scenarios[it.marker] = it
    }

    val requestBodies: List<String> get() = currentScenario.requestBodies
    val accepted: AtomicInteger get() = currentScenario.accepted
    val faults: List<String> get() = currentScenario.faults

    // V4-307: every thread this upstream serves on is started here, before the first arm, never one per
    // connection. A local build scope can cap its tasks (512 here) across every JVM of a
    // parallel ladder, and a thread started per connection hit that cap: "Failed to start the native
    // thread for java.lang.Thread "Thread-225"" (pthread_create EAGAIN, V4-293 green run 1). Its
    // OutOfMemoryError left the accept loop, the connection just accepted was never read or closed, and
    // the refused-tear arm waited out the client's 60 s request timeout with UPSTREAM REQUESTS 0.
    private val pool = ThreadPoolExecutor(
        SERVE_THREADS,
        SERVE_THREADS,
        0L,
        TimeUnit.MILLISECONDS,
        SynchronousQueue(),
        { task -> Thread(task, "tearing-upstream-serve").apply { isDaemon = true } },
    ).apply { val _ = prestartAllCoreThreads() }

    fun start() {
        Thread {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrElse { why ->
                    if (!server.isClosed) currentScenario.faults.add("accept loop ended: $why")
                    return@Thread
                }
                val connection = connections.incrementAndGet()
                // A full pool refuses the connection by name rather than queueing it behind a HOLD serve.
                val dispatched = runCatching { pool.execute { serveRecorded(socket, connection) } }
                dispatched.exceptionOrNull()?.let { why ->
                    currentScenario.faults.add("connection $connection refused: $why")
                    HandledFailures.recordResult(runCatching { socket.close() }, "tear_test.close_refused", LogSink {})
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun stop() {
        HandledFailures.recordResult(runCatching { server.close() }, "tear_test.close_server", LogSink {})
        val _ = pool.shutdownNow()
    }

    fun reset(acts: List<Act>) {
        require(acts.isNotEmpty()) { "a tearing scenario needs an upstream action" }
        val next = Scenario(scenarioNumbers.incrementAndGet(), acts.toList())
        scenarios[next.marker] = next
        currentScenario = next
    }

    fun scenarioMarker(): String = currentScenario.marker

    /** Never throws: a pool thread that ended on a failure would be replaced by a newly started one. */
    private fun serveRecorded(socket: Socket, connection: Int) {
        val served = runCatching { socket.use { serve(it, connection) } }
        served.exceptionOrNull()?.let { why -> currentScenario.faults.add("connection $connection not served: $why") }
    }

    private fun serve(socket: Socket, connection: Int) {
        socket.tcpNoDelay = true
        val body = readRequest(socket.getInputStream())
        val scenario = scenarioFor(body)
        if (scenario == null) {
            currentScenario.faults.add("connection $connection carried no known scenario marker")
            return
        }
        scenario.accepted.incrementAndGet()
        scenario.requestBodies.add(body)
        val act = scenario.nextAct()
        val out = socket.getOutputStream()
        // A client that hung up mid-response is the case under test; the socket closes regardless.
        HandledFailures.recordResult(runCatching { respond(socket, out, act) }, "tear_test.respond", LogSink {})
    }

    private fun respond(socket: Socket, out: OutputStream, act: Act) {
        out.write(
            (
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                    "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                ).toByteArray(),
        )
        out.flush()
        when (act) {
            Act.TEAR_AFTER_CONTENT -> {
                out.chunk(openingFrames() + delta(FIRST_HALF))
                Thread.sleep(TEAR_DELIVERY_PAUSE_MS)
                // Cut INSIDE a chunk whose header promised more bytes than were sent. A missing
                // zero-chunk alone can be read leniently as an end of body; a half-delivered chunk
                // cannot be mistaken for anything but a torn stream, which is the whole point of
                // this arm — an EOF is the case the re-anchor tests already cover.
                out.write("ff\r\n".toByteArray())
                out.write("event: content_bl".toByteArray())
                out.flush()
                Thread.sleep(TEAR_DELIVERY_PAUSE_MS)
            }
            Act.TRUNCATE_BEFORE_CONTENT -> {
                out.chunk(frame("message_start", MESSAGE_START))
                Thread.sleep(TEAR_DELIVERY_PAUSE_MS)
                out.write("ff\r\n".toByteArray())
                out.write("event: content_bl".toByteArray())
                out.flush()
                Thread.sleep(TEAR_DELIVERY_PAUSE_MS)
            }
            Act.RESET_BEFORE_CONTENT -> {
                out.chunk(frame("message_start", MESSAGE_START))
                Thread.sleep(TEAR_DELIVERY_PAUSE_MS)
                socket.setSoLinger(true, 0) // close() now sends RST, not FIN
            }
            Act.FULL -> {
                out.chunk(openingFrames() + delta(SECOND_HALF) + closingFrames())
                out.write("0\r\n\r\n".toByteArray())
                out.flush()
            }
            Act.HOLD_AFTER_CONTENT -> {
                out.chunk(openingFrames() + delta(FIRST_HALF))
                Thread.sleep(HOLD_MS)
            }
            Act.RESET_AFTER_CONTENT -> {
                out.chunk(openingFrames() + delta(FIRST_HALF))
                Thread.sleep(TEAR_DELIVERY_PAUSE_MS)
                socket.setSoLinger(true, 0) // close() now sends RST, not FIN
            }
        }
    }

    private fun readRequest(input: InputStream): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val c = input.read()
            if (c < 0) return ""
            head.append(c.toChar())
        }
        val length = CONTENT_LENGTH.find(head)?.groupValues?.get(1)?.toInt() ?: 0
        val bytes = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(bytes, off, length - off)
            if (n < 0) break
            off += n
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun scenarioFor(body: String): Scenario? =
        SCENARIO_MARKER.find(body)?.value?.let(scenarios::get)

    private class Scenario(id: Int, private val acts: List<Act>) {
        val marker = "$SCENARIO_PREFIX$id"
        val requestBodies = CopyOnWriteArrayList<String>()
        val accepted = AtomicInteger()
        val faults = CopyOnWriteArrayList<String>()
        private val actionIndex = AtomicInteger()

        fun nextAct(): Act = acts.getOrElse(actionIndex.getAndIncrement()) { acts.last() }
    }
}

private val CONTENT_LENGTH = Regex("(?i)content-length:\\s*(\\d+)")

private const val FIRST_HALF = "The answer is "
private const val SECOND_HALF = "forty-two."

private const val MESSAGE_START = """{"type":"message_start","message":{"usage":{"input_tokens":7}}}"""

private fun frame(event: String, data: String): String = "event: $event\ndata: $data\n\n"

private fun openingFrames(): String =
    frame("message_start", MESSAGE_START) +
        frame(
            "content_block_start",
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
        )

private fun delta(text: String): String =
    frame(
        "content_block_delta",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}""",
    )

private fun closingFrames(): String =
    frame("content_block_stop", """{"type":"content_block_stop","index":0}""") +
        frame(
            "message_delta",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""",
        ) +
        frame("message_stop", """{"type":"message_stop"}""")

private fun OutputStream.chunk(payload: String) {
    val bytes = payload.toByteArray()
    write("${bytes.size.toString(16)}\r\n".toByteArray())
    write(bytes)
    write("\r\n".toByteArray())
    flush()
}

private class TearTestAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-tear", "acct-tear")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

private const val INFERENCE_TOKEN = "test-inference-token"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MidStreamTearContinuesTest {

    private val upstream = TearingAnthropicUpstream()
    private lateinit var tmp: java.nio.file.Path
    private val heads = mutableListOf<HeadServer>()
    private val journal = CopyOnWriteArrayList<String>()

    private var prefillPort = 0
    private var honestPort = 0

    /** V4-116: the two heads with the mid-output stall tier ARMED. Everything else about them is
     *  the same head, so an arm that passes here and fails on [prefillPort] is measuring the tier
     *  and nothing else. 1000ms is far below the 120s streamIdle these heads run under — a reply
     *  inside a couple of seconds can only have come from the stall tier. */
    private var stallPrefillPort = 0
    private var stallHonestPort = 0

    @BeforeAll
    fun setUp(@TempDir tempDir: Path) = runBlocking {
        tmp = tempDir
        upstream.start()
        prefillPort = startHead(prefill = true)
        honestPort = startHead(prefill = false)
        stallPrefillPort = startHead(prefill = true, stallMs = STALL_TIER_MS)
        stallHonestPort = startHead(prefill = false, stallMs = STALL_TIER_MS)
        // no warm-up: each head binds before start returns (Ktor Netty bind(...).sync(); V4-139)
    }

    @AfterAll
    fun tearDown() = runBlocking {
        heads.forEach { it.stop() }
        upstream.stop()
    }

    /** Each head's perf file, by the port it bound: the file is named before the head starts, and
     *  the port (0, so the OS assigns one with no lease-then-bind window) is known only after. */
    private val perfFiles = mutableMapOf<Int, java.nio.file.Path>()

    private suspend fun startHead(prefill: Boolean, stallMs: Long? = null): Int {
        val id = heads.size
        val provider = PassthroughProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = if (prefill) "deepseek-like" else "muse-like", label = "claude-splice"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-splice--",
                    models = listOf(ModelEntry("claude-fable-5", "Claude Fable 5", contextWindow = 200_000)),
                    defaultContextWindow = 200_000,
                ),
                pinnedModel = "claude-fable-5",
                auth = TearTestAuth(),
                locations = ProviderLocations(baseUrl = upstream.baseUrl),
                // Deliberately large: no watchdog may fire inside these windows, or the arms
                // measure a stall instead of a tear. [stallMs] arms the V4-116 mid-output
                // stall-re-anchor tier — the ONLY tier small enough to fire here, which is what
                // makes the stall arms below measure the re-anchor rather than the tear.
                watchdog = WatchdogBudget(
                    120.seconds,
                    120.seconds,
                    300.seconds,
                    stallReanchor = stallMs?.milliseconds ?: Duration.INFINITE,
                ),
            ),
            quirks = PassthroughQuirks(
                providerTag = if (prefill) "deepseek-like" else "muse-like",
                reanchorPrefill = prefill,
            ),
            staticHeaders = mapOf("anthropic-version" to "2023-06-01"),
        )
        val head = HeadServer(
            provider = provider,
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 60_000),
                gate = InflightGate({ 4 }),
                log = { line -> journal.add(line) },
            ).let {
                it.copy(
                    // This rig carries its OWN bearer and keys its store files per head, so both come from
                    // the site rather than the fixture's defaults.
                    tokens = HeadDeps.HeadTokens(
                        turnKey = { INFERENCE_TOKEN },
                        managementKey = { it.tokens.operatorToken },
                    ),
                    stores = headStores(tmp, suffix = "-$id"),
                )
            },
        )
        head.start()
        heads.add(head)
        perfFiles[head.port] = tmp.resolve("perf-$id.jsonl")
        return head.port
    }

    /** A raw client socket, exactly the shape HeadServerCollectDisconnectTest uses: a real FIN on
     *  close() with no HTTP-client pool or cancellation semantics in between. */
    private fun openTurn(port: Int): Socket {
        val body = """{"model":"claude-splice--claude-fable-5","stream":true,"max_tokens":64,""" +
            """"messages":[{"role":"user","content":"what is the answer ${upstream.scenarioMarker()}"}]}"""
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 60_000
        val request = "POST /v1/messages HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$port\r\n" +
            "Authorization: Bearer $INFERENCE_TOKEN\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\n" +
            "Connection: close\r\n\r\n" + body
        socket.getOutputStream().write(request.toByteArray())
        socket.getOutputStream().flush()
        return socket
    }

    /** Everything the client receives, to EOF. */
    private fun drainTurn(port: Int): String = openTurn(port).use { socket ->
        val buffer = ByteArray(8 * 1024)
        val seen = StringBuilder()
        while (true) {
            val n = runCatching { socket.getInputStream().read(buffer) }
                .onFailure { HandledFailures.record("tear_test.drain", it, LogSink {}) }
                .getOrDefault(-1)
            if (n < 0) break
            seen.append(String(buffer, 0, n, Charsets.UTF_8))
        }
        seen.toString()
    }

    /** The perf row this head wrote for the turn the client read as [received]. PerfStats appends
     *  through AsyncFileIo, so it is polled rather than read once — the HeadServerCapacityTest idiom.
     *
     *  Found by the turn's own id, never by position: the file is per head and every arm on the same
     *  port appends to it, so "the last row" is the previous arm's row until this turn's append lands
     *  (V4-141 gate of record, 2026-09-20: ARM 7 read ARM 5's `outcome: ok` row). Counting the rows
     *  before the turn was not enough either: on Nov 3, 2026 a loaded pre-push wrote the previous
     *  arm's row after that count, and ARM 7 read it (its id ended _284; the client's ended _285). A
     *  turn whose client read no id falls back to the first row not there at [before]. */
    private fun perfRow(port: Int, before: Int, received: String): String {
        val id = CLIENT_MESSAGE_ID.find(received)?.groupValues?.get(1)
        repeat(PERF_POLLS) {
            val rows = perfRows(port)
            val row = if (id == null) {
                rows.takeIf { it.size > before }?.last()
            } else {
                rows.lastOrNull { it.contains("\"response_message_id\":\"$id\"") }
            }
            if (row != null) return row
            Thread.sleep(PERF_POLL_MS)
        }
        return ""
    }

    private fun perfRowsBefore(port: Int): Int = perfRows(port).size

    private fun perfRows(port: Int): List<String> {
        val file = perfFiles.getValue(port)
        if (!Files.exists(file)) return emptyList()
        return Files.readString(file).lines().filter { it.isNotBlank() }
    }

    private fun reset(vararg acts: Act) {
        upstream.reset(acts.toList())
        journal.clear()
    }

    private fun occurrences(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    private fun diagnostics(received: String): String =
        "\nCLIENT RECEIVED:\n$received\nUPSTREAM ACCEPTED: ${upstream.accepted.get()}\n" +
            "UPSTREAM REQUESTS: ${upstream.requestBodies.size}\nUPSTREAM FAULTS: ${upstream.faults}\nJOURNAL:\n" +
            journal.joinToString("")

    // ARM 1 — the operator's measured failure. Two content frames reach the client, the upstream
    // socket dies, and the turn must come back as ONE message whose remainder was APPENDED.
    @Test
    fun `a tear after content continues and the client reads one coherent message`() {
        reset(Act.TEAR_AFTER_CONTENT, Act.FULL)
        val received = drainTurn(prefillPort)

        assertTrue(
            received.contains(FIRST_HALF),
            "the frames the client already saw must stand" + diagnostics(received),
        )
        assertTrue(received.contains(SECOND_HALF), "the remainder must be appended" + diagnostics(received))
        assertEquals(
            1,
            occurrences(received, "event: message_stop"),
            "a spliced turn ends in exactly ONE terminal" + diagnostics(received),
        )
        assertFalse(
            received.contains("event: error"),
            "a recovered turn shows the client no error" + diagnostics(received),
        )
        assertEquals(
            1,
            occurrences(received, FIRST_HALF),
            "a proxy cannot un-send bytes: the salvaged text must never be replayed to the client" +
                diagnostics(received),
        )
        assertEquals(2, upstream.requestBodies.size, "the continuation must have been POSTed" + diagnostics(received))
        assertTrue(
            upstream.requestBodies[1].contains(FIRST_HALF.trimEnd()),
            "the continuation carries the salvaged text as an assistant prefill" + diagnostics(received),
        )
    }

    // ARM 2 — NEVER BELOW STATUS QUO. The same tear on a head that has NOT been measured to accept
    // an assistant prefill keeps the honest error: an upstream that refuses the prefill shape would
    // answer 400 invalid_request_error, which Claude Code does not retry at all.
    @Test
    fun `the same tear on a head without the prefill quirk keeps the honest error`() {
        reset(Act.TEAR_AFTER_CONTENT, Act.FULL)
        val received = drainTurn(honestPort)

        assertTrue(received.contains("event: error"), "the honest ending is an error event" + diagnostics(received))
        assertTrue(
            received.contains("overloaded_error"),
            "and it stays the retryable type the client understands" + diagnostics(received),
        )
        assertEquals(
            0,
            occurrences(received, "event: message_stop"),
            "an errored turn never claims a clean terminal" + diagnostics(received),
        )
        assertEquals(
            1,
            upstream.requestBodies.size,
            "no continuation may be sent to an upstream that has not been measured to accept one" +
                diagnostics(received),
        )
    }

    // ARM 3 — a tear BEFORE any content frame belongs to the post, one layer below this seam.
    // message_start is structural, never content, so the client has seen nothing it could be shown
    // twice and the request is safely re-issued whole.
    @Test
    fun `a tear before any content frame still recovers through the stream reissue`() {
        reset(Act.RESET_BEFORE_CONTENT, Act.FULL)
        val received = drainTurn(prefillPort)

        assertTrue(received.contains(SECOND_HALF), "the re-issued round answers the turn" + diagnostics(received))
        assertEquals(
            1,
            occurrences(received, "event: message_stop"),
            "one terminal across the reissue" + diagnostics(received),
        )
        assertFalse(received.contains("event: error"), "no error reaches the client" + diagnostics(received))
        assertEquals(2, upstream.requestBodies.size, "the request was re-issued once" + diagnostics(received))
        assertEquals(
            upstream.requestBodies[0],
            upstream.requestBodies[1],
            "a pre-content reissue re-POSTs the ORIGINAL body — it is not a continuation" + diagnostics(received),
        )
    }

    // ARM 5 — THE OPERATOR'S TURN. A tear before the first content frame whose exception class is
    // no socket error: measured against unmodified code, this ended the turn at attempts=1 with
    // `turn ERROR conn-reset ... : stream torn before first client frame`, one upstream request, and
    // every retry budget unspent — the same shape as claude-deepseek session 4b09e038 on 2026-09-16.
    // The post sends it fresh, as it sends any stream torn before the client saw a frame. Nothing
    // was ever shown to the client, so the re-send duplicates nothing.
    @Test
    fun `a chunk stream torn before any content frame is sent fresh instead of ending the turn`() {
        reset(Act.TRUNCATE_BEFORE_CONTENT, Act.FULL)
        val received = drainTurn(prefillPort)

        assertTrue(received.contains(SECOND_HALF), "the turn must come back with an answer" + diagnostics(received))
        assertEquals(
            1,
            occurrences(received, "event: message_stop"),
            "one terminal for the whole turn" + diagnostics(received),
        )
        assertFalse(
            received.contains("event: error"),
            "a turn that recovered shows the client no error" + diagnostics(received),
        )
        assertEquals(2, upstream.requestBodies.size, "the round was re-POSTed once" + diagnostics(received))
    }

    // ARM 6 — the same tear on the head that REJECTS assistant prefill. It recovers too, and it
    // must recover by a VERBATIM re-send: the request the upstream receives the second time has to
    // be byte-identical to the first, or muse answers the recovery with a 400 invalid_request_error
    // that Claude Code will not retry — strictly worse than the honest error this row may not go
    // below.
    @Test
    fun `the torn chunk stream is sent again verbatim on a head that rejects prefill`() {
        reset(Act.TRUNCATE_BEFORE_CONTENT, Act.FULL)
        val before = perfRowsBefore(honestPort)
        val received = drainTurn(honestPort)

        assertTrue(received.contains(SECOND_HALF), "the turn must come back with an answer" + diagnostics(received))
        assertFalse(received.contains("event: error"), "no error reaches the client" + diagnostics(received))
        assertEquals(2, upstream.requestBodies.size, "the round was re-POSTed once" + diagnostics(received))
        assertEquals(
            upstream.requestBodies[0],
            upstream.requestBodies[1],
            "an unmeasured vendor gets its OWN request back, never a prefill" + diagnostics(received),
        )
        // V4-444: and the ROW says which kind of re-POST that was: the post's own retry, which no
        // round controller made and no re-anchor budget paid for.
        val row = perfRow(honestPort, before, received)
        assertTrue(row.contains(RETRIES_FIELD + "1"), "the re-send is one retry of the post, got: " + row)
        assertFalse(row.contains(REANCHORS_FIELD), "no round was started for it, got: " + row)
        assertFalse(row.contains(FROM_SCRATCH_FIELD), "and none was started over, got: " + row)
    }

    // ARM 7 — THE TAG. A converted tear that never recovers (every re-send tears too, until the
    // turn's budget for it is spent) must still be RECORDED under a name of its own: it is what the
    // operator grepped to find this bug at all, so a fix that hid it would have hidden its own
    // successor. Failure-handling slice 4 reads it as the post's own loop does, a stream torn before
    // the client saw a frame, so one budget covers it whichever layer met it, and the row names it
    // as final-design.md section 7 names every torn stream; it was conn-reset while the round read
    // it as an unreachable path. The client bytes and the health attribution are the ones this row
    // already pins elsewhere; this arm pins the perf row alone.
    @Test
    fun `an unrecovered converted tear is recorded as a torn stream`() {
        val tears = Array(TEARS_PAST_BUDGET) { Act.TRUNCATE_BEFORE_CONTENT }
        reset(*tears)
        val before = perfRowsBefore(prefillPort)
        val received = drainTurn(prefillPort)

        assertTrue(
            received.contains("overloaded_error"),
            "the client still reads the honest retryable error" + diagnostics(received),
        )
        val row = perfRow(prefillPort, before, received)
        assertTrue(
            row.contains(PERF_CAUSE_FIELD + PersistedCause.UPSTREAM_TRUNCATED.name + QUOTE),
            "an unrecovered tear must stay greppable as a torn stream, got: " + row + diagnostics(received),
        )
    }

    // ARM 4 — cancellation is not a tear. The client hangs up mid-stream; nothing may turn that
    // into a continuation round, which would be upstream spend with no reader.
    @Test
    fun `a client that hangs up mid-stream never produces a continuation round`() {
        reset(Act.HOLD_AFTER_CONTENT, Act.FULL)
        val socket = openTurn(prefillPort)
        val buffer = ByteArray(4 * 1024)
        val seen = StringBuilder()
        while (!seen.contains(FIRST_HALF)) {
            val n = socket.getInputStream().read(buffer)
            if (n < 0) break
            seen.append(String(buffer, 0, n, Charsets.UTF_8))
        }
        assertTrue(seen.contains(FIRST_HALF), "precondition: the client must be mid-stream$seen")
        socket.close()

        // Long enough for a continuation to have been POSTed if one were ever going to be: the
        // upstream is still holding the first connection open for HOLD_MS.
        Thread.sleep(HOLD_MS + 1_500)
        assertEquals(
            1,
            upstream.requestBodies.size,
            "a hang-up must not buy the upstream another round" + diagnostics(seen.toString()),
        )
    }

    // ARM 10 — V4-116 (3), the tear KIND the census could not find. Every post-content shape above
    // dies by a FIN or by a torn chunk; an RST kills the socket outright and the reader sees a
    // SocketException instead of an EOF. The claim under test is that this kind is not special:
    // the translator's IOException catch already turns it into a truncation WITH its partial, so a
    // post-content reset reaches the same re-anchor. If it does not, this is the arm that says so.
    @Test
    fun `a reset after content continues like the torn chunk it is`() {
        reset(Act.RESET_AFTER_CONTENT, Act.FULL)
        val received = drainTurn(prefillPort)

        assertTrue(received.contains(FIRST_HALF), "the delivered prefix must stand" + diagnostics(received))
        assertTrue(
            received.contains(SECOND_HALF),
            "an RST after content must reach the SAME re-anchor a torn chunk does" + diagnostics(received),
        )
        assertEquals(
            1,
            occurrences(received, "event: message_stop"),
            "one terminal across the re-anchor" + diagnostics(received),
        )
        assertFalse(received.contains("event: error"), "no error reaches the client" + diagnostics(received))
        assertEquals(2, upstream.requestBodies.size, "the continuation must have been POSTed" + diagnostics(received))
    }
}
