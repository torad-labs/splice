// NEW: V4-456 — blocked request work cannot pin Netty and queue another session's turn.
package splice.head

import com.sun.net.httpserver.HttpServer
import io.netty.util.concurrent.FastThreadLocalThread
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.ClientAuthProvider
import splice.core.auth.ForeignHostLog
import splice.core.failure.HeadVoice
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.parse.AnthropicTurnBody
import splice.core.perf.PerfKeys
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.admission.AdmissionErrorBody
import splice.head.admission.AdmissionGate
import splice.head.admission.AdmissionResponses
import splice.head.admission.AdmissionTelemetry
import splice.head.admission.AdmissionWindow
import splice.head.admission.HeadAdmission
import splice.head.compact.CompactionPreflight
import splice.head.compact.CompactionReplay
import splice.head.turn.TurnDriver
import splice.head.turn.TurnPreparation
import splice.http.ingress.HeapIngress
import splice.storage.io.AsyncFileIo
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.RoundInterceptor
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

// Real time is the observable: virtual time cannot measure another connection's socket-delivery gap.
private const val BLOCK_MS = 2_000L

// The release barrier stays closed until the test ends, so a starved next turn never starts while it is closed
// and a loaded host only starts it late. The concurrent test waits for that event, with no deadline but the client
// timeout; the timings it measures are published, not bounded.

// The share of its pace a stream must keep while a sibling blocks: half, where a held stream keeps none.
private const val MIN_PACE = 0.5
private const val CLIENT_TIMEOUT_MS = 15_000
private const val UPSTREAM_INTERVAL_MS = 10L

// The stub's stream lasts this long by the clock, a delta every interval or as often as the host's timers allow. A Mac
// session under a detached tmux has its timers coalesced, so a 10 ms wait takes about 40: counted waits (350 of them)
// stretched each stream to 14 s, past the client timeout, and 65 released preparations further still.
private const val UPSTREAM_SPAN_MS = 3_500L
private const val WARM_DELTAS = 5
private const val BLOCKED_PREPARATIONS = 65

class HeadEngineDispatchTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `a blocking collect drive cannot queue another session behind its call thread`(
        reporter: TestReporter,
    ) = runBlocking {
        interference(reporter, collectWait = true)
    }

    @Test
    fun `the local token estimate also leaves the Netty call thread`() = runBlocking {
        DispatchUpstream().use { upstream ->
            val onNetty = CompletableFuture<Boolean>()
            val deps = headDeps(
                tmp,
                log = { line ->
                    if (line.contains("count_tokens estimate=")) {
                        onNetty.complete(Thread.currentThread() is FastThreadLocalThread)
                    }
                },
            )
            val engine = dispatchEngine(dispatchProvider(upstream.baseUrl), deps)
            engine.start(callThreads = 1)
            try {
                Socket("127.0.0.1", engine.port).use { socket ->
                    socket.soTimeout = CLIENT_TIMEOUT_MS
                    writePost(socket, engine.port, "count", path = "/v1/messages/count_tokens")
                    val reply = socket.getInputStream().bufferedReader().readText()
                    assertTrue(reply.contains("input_tokens"), "the local estimate must still be served")
                }
                val ranOnNetty = onNetty.get(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                assertTrue(!ranOnNetty, "count_tokens work must not occupy a Netty call thread: $ranOnNetty")
            } finally {
                engine.stop()
                assertTrue(AsyncFileIo.drain())
            }
        }
    }

    @Test
    fun `sixty five blocked preparations leave shared IO and another session free`(
        reporter: TestReporter,
    ) = runBlocking {
        DispatchUpstream().use { upstream ->
            val blocker = DispatchBlocker(collectWait = false, sessions = BLOCKED_PREPARATIONS)
            val deps = headDeps(tmp, log = {})
            val provider = DispatchProvider(dispatchProvider(upstream.baseUrl), blocker)
            val engine = dispatchEngine(provider, deps)
            engine.start(callThreads = 1)
            try {
                observeConcurrent(engine.port, blocker, reporter)
            } finally {
                engine.stop()
                assertTrue(AsyncFileIo.drain())
            }
        }
    }

    @Test
    fun `request arrival includes the dispatcher hop without moving legacy first byte`() = runBlocking {
        DispatchUpstream().use { upstream ->
            val dispatcher = HeldCallDispatcher(Dispatchers.IO)
            val engine = dispatchEngine(dispatchProvider(upstream.baseUrl), headDeps(tmp, log = {}))
            engine.start(callThreads = 1, callDispatcher = dispatcher)
            try {
                val reply = async(Dispatchers.IO) { postAndRead(engine.port, "hop", stream = true) }
                assertTrue(dispatcher.entered.await(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS))
                CountDownLatch(1).await(BLOCK_MS, TimeUnit.MILLISECONDS)
                dispatcher.release.countDown()
                assertTrue(reply.await().contains("message_stop"))
                assertTrue(AsyncFileIo.drain())
                val row = Files.readAllLines(tmp.resolve("perf.jsonl"))
                    .map { Json.parseToJsonElement(it).jsonObject }
                    .single { it["session_id"]?.jsonPrimitive?.content == "synthetic-hop" }
                val arrival = row.getValue(PerfKeys.ARRIVAL_TO_FIRST_CLIENT_BYTE_MS).jsonPrimitive
                assertTrue(!arrival.isString, "request timing must remain numeric")
                val legacy = row.getValue(PerfKeys.FIRST_BYTE).jsonPrimitive.long
                assertTrue(dispatcher.heldMs >= BLOCK_MS, "the real dispatcher must actually hold the request")
                assertTrue(arrival.long >= legacy + BLOCK_MS, row.toString())
            } finally {
                dispatcher.release.countDown()
                engine.stop()
                assertTrue(AsyncFileIo.drain())
            }
        }
    }

    private suspend fun observeConcurrent(
        port: Int,
        blocker: DispatchBlocker,
        reporter: TestReporter,
    ) = coroutineScope {
        // Warm the real round, including lazy transport/class initialization, before measuring queueing.
        assertTrue(postAndRead(port, "warm", stream = false).contains("\"content\""))
        // No wall-clock window: the barrier stays closed until the finally block, so the IO probe and the next turn
        // can only complete if the 65 blocked preparations left shared IO and the call threads free.
        val replies = List(BLOCKED_PREPARATIONS) { postAsync(port, "block-$it", stream = true) }
        try {
            val together = blocker.entered.await(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            reporter.publishEntry(
                "concurrent_preparations_entered",
                (BLOCKED_PREPARATIONS - blocker.entered.count).toString(),
            )
            val submitted = System.nanoTime()
            val fileLane = async(Dispatchers.IO) { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - submitted) }
            val probeMs = withTimeout(CLIENT_TIMEOUT_MS.toLong()) { fileLane.await() }
            reporter.publishEntry("shared_io_probe_ms", probeMs.toString())
            assertTrue(together, "all sixty five preparations must enter while the release barrier is closed")
            assertTrue(blocker.finished.count == BLOCKED_PREPARATIONS.toLong(), "no blocked preparation may finish")
            val startMs = firstEventMs(port)
            reporter.publishEntry("next_turn_start_ms", startMs.toString())
            assertTrue(
                blocker.finished.count == BLOCKED_PREPARATIONS.toLong(),
                "the next turn must start before the barrier opens",
            )
            assertTrue(!blocker.onNetty, "preparations must not occupy Netty call threads")
        } finally {
            blocker.release.countDown()
        }
        val left = blocker.finished.await(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        assertTrue(left, "all preparations must leave the barrier")
        replies.forEach { reply ->
            assertTrue(reply.get(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS).contains("message_stop"))
        }
    }

    private fun observe(port: Int, blocker: DispatchBlocker, reporter: TestReporter) {
        DispatchStream(port).use { stream ->
            stream.start()
            assertTrue(stream.warm.await(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS))
            val sibling = postAsync(port, "block", stream = !blocker.collectWait)
            assertTrue(blocker.entered.await(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS))
            val startedMs = firstEventMs(port)
            val siblingBody = sibling.get(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            assertTrue(siblingBody.contains(if (blocker.collectWait) "\"content\"" else "message_stop"))
            val delivered = stream.finished.get(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            assertTrue(delivered.contains("message_stop"), "the streaming call must end cleanly")
            val gapMs = TimeUnit.NANOSECONDS.toMillis(stream.maxGapNs.get())
            val kind = if (blocker.collectWait) "collect_wait" else "request_build"
            reporter.publishEntry("${kind}_stream_gap_ms", gapMs.toString())
            reporter.publishEntry("${kind}_next_turn_start_ms", startedMs.toString())
            reporter.publishEntry("sibling_block_ms", blocker.elapsedMs.toString())
            reporter.publishEntry("sibling_on_netty_thread", blocker.onNetty.toString())
            assertTrue(blocker.elapsedMs >= BLOCK_MS, "the injected block must actually run")
            // A held stream delivers nothing across the block, so its pace there is near zero. One late delta on a busy
            // host costs the pace a few deltas, so the pace tells a stall from load where a single gap cannot.
            val pace = stream.paceWithin(blocker.window)
            reporter.publishEntry("${kind}_stream_pace_in_block", "%.2f".format(pace))
            assertTrue(pace >= MIN_PACE, "${kind}_stream_pace_in_block=$pace; floor=$MIN_PACE; max gap $gapMs ms")
            // The hold lasts BLOCK_MS, so a next turn it starved would start only after it: half the hold tells a
            // stall from a loaded host.
            val deadlineMs = BLOCK_MS / 2
            assertTrue(startedMs < deadlineMs, "${kind}_next_turn_start_ms=$startedMs; deadline=$deadlineMs")
            assertTrue(!blocker.onNetty, "request work must not occupy a Netty call thread")
        }
    }

    private suspend fun interference(reporter: TestReporter, collectWait: Boolean) {
        DispatchUpstream().use { upstream ->
            val blocker = DispatchBlocker(collectWait)
            val deps = headDeps(tmp, log = {})
            val provider = DispatchProvider(dispatchProvider(upstream.baseUrl), blocker)
            val engine = dispatchEngine(provider, deps)
            engine.start(callThreads = 1)
            try {
                observe(engine.port, blocker, reporter)
            } finally {
                engine.stop()
                assertTrue(AsyncFileIo.drain(), "queued writes must settle before temporary files are deleted")
            }
        }
    }
}

/** Only the first dispatch is held; the route must stamp arrival before this runnable starts. */
internal class HeldCallDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    private val first = AtomicBoolean(true)
    private val elapsed = AtomicLong()
    val heldMs: Long get() = elapsed.get()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        delegate.dispatch(context) {
            if (first.compareAndSet(true, false)) {
                val started = System.nanoTime()
                entered.countDown()
                assertTrue(release.await(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS))
                elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            }
            block.run()
        }
    }
}

private class DispatchBlocker(val collectWait: Boolean, private val sessions: Int = 1) {
    val entered = CountDownLatch(sessions)
    val finished = CountDownLatch(sessions)
    val release = CountDownLatch(1)
    private val elapsed = AtomicLong()
    private val netty = AtomicBoolean()
    private val startedAt = AtomicLong()
    private val endedAt = AtomicLong()

    /** The block's span on the System.nanoTime clock, which the stream stamps its deltas with. */
    val window: LongRange get() = startedAt.get()..endedAt.get()
    val elapsedMs: Long get() = elapsed.get()
    val onNetty: Boolean get() = netty.get()

    fun block() {
        val started = System.nanoTime()
        startedAt.compareAndSet(0L, started)
        if (Thread.currentThread() is FastThreadLocalThread) netty.set(true)
        entered.countDown()
        if (sessions > 1) {
            assertTrue(release.await(CLIENT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS), "the barrier must be released")
        } else if (collectWait) {
            CountDownLatch(1).await(BLOCK_MS, TimeUnit.MILLISECONDS)
        } else {
            val until = started + TimeUnit.MILLISECONDS.toNanos(BLOCK_MS)
            while (System.nanoTime() < until) Thread.onSpinWait()
        }
        endedAt.accumulateAndGet(System.nanoTime(), ::maxOf)
        elapsed.accumulateAndGet(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), ::maxOf)
        finished.countDown()
    }
}

private class DispatchProvider(private val base: Provider, private val blocker: DispatchBlocker) : Provider by base {
    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn {
        val blocked = body.raw["system"]?.jsonPrimitive?.content?.startsWith("block") == true
        if (blocked && !blocker.collectWait) blocker.block()
        val built = base.buildTurn(body, compact, sessionId)
        return if (blocked && blocker.collectWait) {
            built.copy(
                roundInterceptor = RoundInterceptor { wire, _, post ->
                    blocker.block()
                    post(wire)
                },
            )
        } else {
            built
        }
    }
}

internal fun dispatchProvider(baseUrl: String): Provider = TestResponsesProvider(
    tuning = ProviderTuning(
        name = ProviderName(key = "synthetic", label = "synthetic"),
        catalog = ModelCatalog(
            discoveryPrefix = "synthetic-",
            models = listOf(ModelEntry("synthetic", contextWindow = 272_000)),
            defaultContextWindow = 272_000,
        ),
        pinnedModel = "synthetic",
        auth = ClientAuthProvider("synthetic"),
        locations = ProviderLocations(baseUrl = baseUrl),
        watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
    ),
    reasoning = ReasoningSettings(ReasoningDisplay.OFF, false, "high", null),
)

// The real composition, with only the engine exposed so the call group has deterministic affinity.
internal fun dispatchEngine(provider: Provider, deps: HeadDeps): HeadEngine {
    val replay = CompactionReplay(deps.stores.compaction.compactionRecordings)
    val driver = TurnDriver(provider, deps, replay, voice = testHeadVoice)
    val window = AdmissionWindow().apply { open() }
    val responses = AdmissionResponses(HeadVoice("scripted", loginCommand = null))
    val auth = ClientAuth(deps, responses, ForeignHostLog("synthetic", deps.log), forwardsOnly = true)
    val reader = RequestBodyReader(deps.policy.requestReadTimeoutMs)
    val parse = AnthropicBodyParse()
    val gate = AdmissionGate(
        provider,
        deps,
        window,
        responses,
        CompactionPreflight(provider.catalog, deps.stores.perfStats),
    )
    val diagnostics = HeadDiagnostics(provider, deps.traffic.gate, driver, deps.stores.captures.wireTap)
    val admission = HeadAdmission(
        deps,
        gate,
        AdmissionTelemetry(deps.traffic.gate, deps.seams.clock),
        TurnPreparation(provider, deps, reader, parse, auth, replay),
        responses,
        driver,
    )
    val count = CountTokens(provider, deps, gate, reader, parse, responses)
    return HeadEngine(
        HeadListen(0),
        { line -> deps.log("[${provider.key}] $line") },
        HeadHandlers(diagnostics, HeadModelListing(provider, null), admission, count),
        auth,
        HeapIngress(
            deps.seams.requestMaterializationGate.heap,
            deps.policy.maxRequestBytes,
            AdmissionErrorBody(HeadVoice("splice", loginCommand = null)),
            deps.seams.requestMaterializationGate.limitBytes,
        ),
    )
}

private class DispatchStream(private val port: Int) : AutoCloseable {
    private val socket = Socket("127.0.0.1", port).apply { soTimeout = CLIENT_TIMEOUT_MS }
    val warm = CountDownLatch(1)
    val finished = CompletableFuture<String>()
    val maxGapNs = AtomicLong()
    private val stamps = CopyOnWriteArrayList<Long>()

    /** How much of the stream's deltas arrived inside [window], against the share of the stream's time the window
     *  covers: 1.0 is a stream that kept its pace through the window, 0.0 one that was held across it. */
    fun paceWithin(window: LongRange): Double {
        val at = stamps.toList()
        val span = at.last() - at.first()
        val expected = (window.last - window.first).toDouble() / span
        return (at.count { it in window }.toDouble() / at.size) / expected
    }

    fun start() {
        writePost(socket, port, "steady")
        Thread.ofVirtual().start {
            try {
                val text = StringBuilder()
                var previous = 0L
                var deltas = 0
                socket.getInputStream().bufferedReader().useLines { lines ->
                    for (line in lines) {
                        text.appendLine(line)
                        if (line.startsWith("event: content_block_delta")) {
                            val now = System.nanoTime()
                            stamps += now
                            if (previous != 0L) maxGapNs.accumulateAndGet(now - previous, ::maxOf)
                            previous = now
                            deltas += 1
                            if (deltas == WARM_DELTAS) warm.countDown()
                        }
                    }
                }
                finished.complete(text.toString())
            } catch (failure: Exception) {
                finished.completeExceptionally(failure)
            }
        }
    }

    override fun close() {
        socket.close()
    }
}

private fun postAsync(port: Int, system: String, stream: Boolean): CompletableFuture<String> {
    val result = CompletableFuture<String>()
    Thread.ofVirtual().start {
        try {
            result.complete(postAndRead(port, system, stream))
        } catch (failure: Exception) {
            result.completeExceptionally(failure)
        }
    }
    return result
}

private fun postAndRead(port: Int, system: String, stream: Boolean): String = Socket("127.0.0.1", port).use { socket ->
    socket.soTimeout = CLIENT_TIMEOUT_MS
    writePost(socket, port, system, stream)
    socket.getInputStream().bufferedReader().readText()
}

private fun firstEventMs(port: Int): Long = Socket("127.0.0.1", port).use { socket ->
    socket.soTimeout = CLIENT_TIMEOUT_MS
    val started = System.nanoTime()
    writePost(socket, port, "next")
    val reply = socket.getInputStream().bufferedReader()
    val status = reply.readLine()
    val first = reply.lineSequence().first { it.startsWith("event:") }
    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
    assertTrue(status.startsWith("HTTP/1.1 200"), "the next turn must be served: $status")
    assertEquals("event: message_start", first, "a served turn opens its message; an error is no start")
    elapsedMs
}

internal fun writePost(
    socket: Socket,
    port: Int,
    system: String,
    stream: Boolean = true,
    path: String = "/v1/messages",
) {
    val body =
        """{"model":"synthetic-synthetic","stream":$stream,"max_tokens":512,"system":"$system",""" +
            """"messages":[{"role":"user","content":"synthetic"}]}"""
    val bytes = body.toByteArray(Charsets.UTF_8)
    val headers = "POST $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
        "Authorization: Bearer test-inference-token\r\nContent-Type: application/json\r\n" +
        "X-Claude-Code-Session-Id: synthetic-$system\r\n" +
        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
    socket.getOutputStream().write(headers.toByteArray(Charsets.US_ASCII))
    socket.getOutputStream().write(bytes)
    socket.getOutputStream().flush()
}

private class DispatchUpstream : AutoCloseable {
    private val workers = Executors.newVirtualThreadPerTaskExecutor()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val closed = AtomicBoolean(false)
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = workers
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                fun event(payload: String) {
                    output.write("data: $payload\n\n".toByteArray(Charsets.UTF_8))
                    output.flush()
                }
                event("""{"type":"response.output_item.added","output_index":0,"item":{"type":"message"}}""")
                val ends = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(UPSTREAM_SPAN_MS)
                while (!closed.get() && System.nanoTime() < ends) {
                    event("""{"type":"response.output_text.delta","output_index":0,"delta":"x"}""")
                    CountDownLatch(1).await(UPSTREAM_INTERVAL_MS, TimeUnit.MILLISECONDS)
                }
                event("""{"type":"response.output_item.done","output_index":0}""")
                event(
                    """{"type":"response.completed","response":{"id":"synthetic",""" +
                        """"status":"completed","output":[],"usage":{"input_tokens":1,"output_tokens":350}}}""",
                )
            }
            exchange.close()
        }
        server.start()
    }

    override fun close() {
        closed.set(true)
        server.stop(0)
        workers.close()
    }
}
