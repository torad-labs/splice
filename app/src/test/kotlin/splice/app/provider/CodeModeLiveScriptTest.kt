// NEW: V4-456, reversed Oct 12: a GPT code-mode script never reaches the client, in any block, while
// the model writes it. What stays live is the connection: a scripted upstream sends one script delta at a time and
// waits, with a deadline, for the client to read a keepalive from the head's response before it sends the next. A head
// that stops keeping the stream alive while a long script is written lets the deadline pass, so that delta is recorded
// as late. Reasoning summaries are pinned in the stream tests; here the client's wire must carry no script text.
// Oct 23, 2026: exec runs once its whole item has arrived, as Codex runs it, so the script's tool call reaches the client
// after the round completes, and the rest of the script runs when its result comes back.
package splice.app.provider

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readLine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import splice.codemode.WORKER_START_TIMEOUT_MS
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeBridge
import splice.core.auth.Credentials
import splice.core.turn.TurnMeta
import splice.head.HeadServer
import splice.head.headDeps
import splice.upstream.Provider
import splice.upstream.WsRound
import splice.upstream.WsRoundAbort
import splice.upstream.WsRoundRunner
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

// why: the scenario boots a real code-mode worker JVM and then streams a short script.
private const val LIVE_TEST_SECONDS = 90L

// why: the product allows the worker WORKER_START_TIMEOUT_MS to start; the bound adds room for the rest of the turn.
private const val WORKER_BOUND_MS = WORKER_START_TIMEOUT_MS + 5_000L

// why: the head's keepalive interval is two seconds; the bound adds room for scheduling jitter on a loaded box.
private const val LIVE_BOUND_MS = 4_000L

// why: the head writes its keepalive as an SSE comment line starting with this prefix.
private const val KEEPALIVE_PREFIX = ": ping"

private const val NANOS_PER_MS = 1_000_000L
private const val LATE = -1L
private const val LOG_CHARS = 7000
private const val SEEN_CHARS = 900

class CodeModeLiveScriptTest {
    private val seen = java.util.concurrent.ConcurrentLinkedQueue<String>()

    @Test
    @Timeout(LIVE_TEST_SECONDS)
    fun `no script text reaches the client while the script runs through a tool call and its resume`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val upstream = TimedScriptUpstream()
        val logs = ConcurrentLinkedQueue<String>()
        val runtime = StatementGatewayRuntime()
        val bridge = CodexCodeModeBridge(
            CodeModeBridgeConfig(
                runtimes = { runtime },
                state = CodeModeStateLocation(tmp.resolve("records"), tmp.resolve("legacy.json")),
                log = { line -> logs += line },
            ),
        )
        // The upstream waits for the first visible heartbeat before sending script deltas. The default 30 s
        // socket read races that heartbeat, so give both HTTP legs the scenario's budget.
        val scenarioMs = TimeUnit.SECONDS.toMillis(LIVE_TEST_SECONDS)
        val head = HeadServer(
            codexCodeModeProvider("live-script-test", upstream.url, bridge, log = { line -> logs += line }),
            0,
            headDeps(
                tmp,
                upstream = UpstreamClient(totalTimeoutMs = scenarioMs),
                log = { line -> logs += line },
                gate = InflightGate({ 4 }, maxQueued = { 4 }),
            ),
        )
        val client = HttpClient(CIO) { engine { requestTimeout = scenarioMs } }
        try {
            head.start()
            val booted = launch { withTimeout(WORKER_BOUND_MS) { runtime.started.await() } }
            val url = "http://127.0.0.1:${head.port}/v1/messages"
            val assistant = checkNotNull(reader(client, url, REQUEST, upstream)) {
                "the script's tool call never reached the client; " +
                    diagnosis(upstream, runtime, upstream.timedLateness.toList(), logs)
            }
            reader(client, url, resumedRequest(assistant), upstream)
            booted.join()
            val written = upstream.scriptDone.await(WORKER_BOUND_MS, TimeUnit.MILLISECONDS)
            val lateness = upstream.timedLateness.toList()
            assertTrue(written, diagnosis(upstream, runtime, lateness, logs))
            assertEquals(upstream.chunks.size, lateness.size, diagnosis(upstream, runtime, lateness, logs))
            assertFalse(LATE in lateness, diagnosis(upstream, runtime, lateness, logs))
            assertTrue(runtime.completed.isCompleted, diagnosis(upstream, runtime, lateness, logs))
            assertTrue(
                seen.none { "piece" in it || "tools." in it },
                "the script reached the client: $seen; ${diagnosis(upstream, runtime, lateness, logs)}",
            )
        } finally {
            upstream.close()
            head.stop()
            runtime.close()
            client.close()
        }
    }

    /** A folding code-mode round whose websocket draft fails before any client frame is answered again over SSE on
     *  the same code-mode sink. The draft goes whole, its blocks with its text, so the client reads only the SSE
     *  answer and the turn ends cleanly. While the draft's block outlived the discard, the answer's cleanup closed it
     *  on the fold buffer, which failed the turn at flush ("Key -1 is missing"). */
    @Test
    @Timeout(LIVE_TEST_SECONDS)
    fun `a failed websocket draft on a folding code-mode turn leaves the client only the SSE answer`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val upstream = SseAnswerUpstream()
        val runtime = StatementGatewayRuntime()
        val bridge = CodexCodeModeBridge(
            CodeModeBridgeConfig(
                runtimes = { runtime },
                state = CodeModeStateLocation(tmp.resolve("records"), tmp.resolve("legacy.json")),
                log = {},
            ),
        )
        // A model codex cuts, so its turns run round by round (CodexReplies); the fold's knobs are gone.
        val codex = codexCodeModeProvider("live-script-test", upstream.url, bridge, FOLDING_MODEL)
        val draft = DraftThenFailure()
        val folding = object : Provider by codex {
            override val wsRunner: WsRoundRunner = draft
        }
        val head = HeadServer(folding, 0, headDeps(tmp, log = {}))
        val client = HttpClient(CIO)
        try {
            head.start()
            val answer = client.post("http://127.0.0.1:${head.port}/v1/messages") {
                bearerAuth("test-inference-token")
                headers.append("x-claude-code-session-id", "fold-draft-session")
                setBody(REQUEST.replace("gpt-5.6-sol", FOLDING_MODEL))
            }.bodyAsText()
            assertEquals(draft.events, draft.sent.toList(), "the head read the whole draft and its failure first")
            assertTrue(answer.contains("SSE ANSWER"), answer)
            assertFalse(answer.contains("WS DRAFT"), answer)
            assertTrue(answer.contains("message_stop") && !answer.contains("event: error"), answer)
        } finally {
            head.stop()
            runtime.close()
            client.close()
            upstream.close()
        }
    }

    /** What the failure says about the run: each timed delta's lateness, how the scripted upstream ended, whether the
     *  script finished, and what both sides saw. */
    private suspend fun diagnosis(
        upstream: TimedScriptUpstream,
        runtime: StatementGatewayRuntime,
        lateness: List<Long>,
        logs: Collection<String>,
    ): String {
        val finished = runtime.completed.takeIf { it.isCompleted }?.await()
        return "the head must keep the stream alive within $LIVE_BOUND_MS ms of each script delta; " +
            "${lateness.size} timed deltas (ms, -1 late): $lateness; ${upstream.scriptEnd}; " +
            "script finished: $finished; calls: ${runtime.calls.size}; " +
            "upstream trail: ${upstream.trail.joinToString(" ")}; " +
            "client saw: ${seen.joinToString(" || ").take(SEEN_CHARS)}; " +
            "log: ${logs.joinToString(" | ").take(LOG_CHARS)}"
    }

    /** Reads one response as it streams, telling the upstream when it opens and of each keepalive. Answers the assistant
     *  message the client would replay, as its tool_use blocks end it, or null when the response ended without a call. */
    private suspend fun reader(
        client: HttpClient,
        url: String,
        request: String,
        upstream: TimedScriptUpstream,
    ): JsonArray? {
        val replay = StreamedBlocks()
        client.preparePost(url) {
            bearerAuth("test-inference-token")
            headers.append("x-claude-code-session-id", "live-script-session")
            setBody(request)
        }.execute { response ->
            upstream.opened.countDown()
            val channel = response.bodyAsChannel()
            var line = channel.readLine()
            while (line != null) {
                if (line.startsWith(KEEPALIVE_PREFIX)) upstream.keepalives.release()
                if (line.startsWith("data: ")) {
                    val event = Json.parseToJsonElement(line.removePrefix("data: ")).jsonObject
                    replay.take(event)
                    seen += event.toString()
                }
                line = channel.readLine()
            }
        }
        return JsonArray(replay.blocks()).takeIf { blocks ->
            blocks.any { it.jsonObject["type"]?.jsonPrimitive?.content == "tool_use" }
        }
    }

    private fun resumedRequest(assistant: JsonArray): String {
        val callId = assistant.map { it.jsonObject }.first { it["type"]?.jsonPrimitive?.content == "tool_use" }
            .getValue("id").jsonPrimitive.content
        return """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,"messages":[
            {"role":"user","content":"go"},
            {"role":"assistant","content":$assistant},
            {"role":"user","content":[{"type":"tool_result","tool_use_id":"$callId","content":"read-result"}]}],
            "tools":[{"name":"Read","description":"Read a synthetic fixture","input_schema":{"type":"object"}}]}"""
    }
}

/** A model whose reasoning codex's backend cuts, so a turn on it is a folding one. */
private const val FOLDING_MODEL = "gpt-5.6-luna"

private const val REQUEST =
    """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,
        "messages":[{"role":"user","content":"go"}],
        "tools":[{"name":"Read","description":"Read a synthetic fixture","input_schema":{"type":"object"}}]}"""

/** An upstream whose exec script streams one delta at a time. The first leaves once the client's response is open: the
 *  head holds the status, and its keepalives with it, until the turn has something visible to say (PendingSse). Each
 *  after it, and the end of the round, leaves only after the client has read a keepalive that came after the delta
 *  before it, or after [LIVE_BOUND_MS] without one. Then the head runs the whole script. */
private class TimedScriptUpstream {
    /** The script, one delta each. */
    val chunks = listOf(
        "text ('piece 0');\n",
        "text ('piece 1');\n",
        "text ('piece 2');\n",
        "text ('piece 3');\n",
        "await tools.Read({});\ntext (",
        "'piece 4');\n",
        "text ('piece 5');\n",
        "text ('piece 6');\n",
    )

    /** Counted down when the scripted response has left the upstream, written or not. */
    val scriptDone = CountDownLatch(1)

    @Volatile var scriptEnd: String = "script completed"

    /** Counted down when the client has its response's status. */
    val opened = CountDownLatch(1)

    /** One permit per keepalive the client read. */
    val keepalives = Semaphore(0)

    /** For each delta, ms from its flush to the client's next keepalive; [LATE] when none came in time. */
    val timedLateness = ConcurrentLinkedQueue<Long>()
    private val pool = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private var posts = 0
    private val startedNanos = System.nanoTime()
    val trail = ConcurrentLinkedQueue<String>()

    fun elapsed(): Long = (System.nanoTime() - startedNanos) / NANOS_PER_MS

    fun mark(what: String) {
        trail += "$what@${(System.nanoTime() - startedNanos) / NANOS_PER_MS}"
    }
    val url: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = pool
        server.createContext("/responses", ::respond)
        server.start()
    }

    private fun respond(exchange: HttpExchange) {
        val attempt = synchronized(this) { ++posts }
        exchange.requestBody.readAllBytes()
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        try {
            exchange.responseBody.use { output -> if (attempt == 1) script(output) else answer(output) }
        } catch (failure: java.io.IOException) {
            if (attempt == 1) {
                scriptEnd = "upstream write failed after ${timedLateness.size} timed deltas at ${elapsed()} ms: " +
                    "${failure.message}"
            }
        } finally {
            if (attempt == 1) scriptDone.countDown()
        }
    }

    private fun script(output: java.io.OutputStream) {
        output.responsesEvent(
            """{"type":"response.output_item.added","output_index":0,"item":{
                "type":"custom_tool_call","id":"script-item","call_id":"script-call","name":"exec","input":""}}""",
        )
        check(opened.await(WORKER_BOUND_MS, TimeUnit.MILLISECONDS)) { "the client's response never opened" }
        chunks.forEachIndexed { index, chunk ->
            output.execDelta(chunk)
            mark("c$index")
            timedLateness += awaitClient(keepalives)
        }
        output.responsesEvent(
            """{"type":"response.completed","response":{"id":"script-response","status":"completed",
                "usage":{"input_tokens":100,"output_tokens":7},"output":[{
                "type":"custom_tool_call","id":"script-item","call_id":"script-call","name":"exec",
                "input":${JsonPrimitive(chunks.joinToString(""))}}]}}""",
        )
    }

    private fun awaitClient(sawThinking: Semaphore): Long {
        // Keepalives read before this delta say nothing about the stream after it.
        sawThinking.drainPermits()
        val sentAt = System.nanoTime()
        val seen = sawThinking.tryAcquire(LIVE_BOUND_MS, TimeUnit.MILLISECONDS)
        return if (seen) (System.nanoTime() - sentAt) / NANOS_PER_MS else LATE
    }

    private fun answer(output: java.io.OutputStream) {
        output.responsesEvent(
            """{"type":"response.output_item.added","output_index":0,"item":{
                "type":"message","id":"answer-item","role":"assistant","content":[]}}""",
        )
        output.responsesEvent(
            """{"type":"response.completed","response":{"id":"answer-response","status":"completed",
                "usage":{"input_tokens":11,"output_tokens":3},"output":[{
                "type":"message","id":"answer-item","role":"assistant",
                "content":[{"type":"output_text","text":"done"}]}]}}""",
        )
    }

    fun close() {
        scriptDone.countDown()
        server.stop(0)
        pool.shutdownNow()
    }
}

/** A websocket round that writes a text draft and then fails, before the fold buffer lets any of it reach the client. */
private class DraftThenFailure : WsRoundRunner {
    private var attempted = false
    val events = listOf(
        """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"draft-item"}}""",
        """{"type":"response.output_text.delta","output_index":0,"delta":"WS DRAFT"}""",
        """{"type":"response.failed","response":{"status":"failed"}}""",
    )

    /** The events the head has taken off the socket, in order. */
    val sent = ConcurrentLinkedQueue<String>()

    override suspend fun attempt(
        bodyJson: String,
        meta: TurnMeta,
        turnHeaders: Map<String, String>,
        creds: Credentials,
    ): WsRound? {
        if (attempted) return null
        attempted = true
        val round = flow {
            events.forEach {
                sent += it
                emit(Json.parseToJsonElement(it).jsonObject)
            }
        }
        return WsRound(round, WsRoundAbort {})
    }

    override fun isFailureTerminal(event: JsonObject): Boolean =
        event["type"]?.jsonPrimitive?.content == "response.failed"

    override fun roundEnded(meta: TurnMeta, ok: Boolean) = Unit

    override fun roundBypassed(meta: TurnMeta) = Unit
}

/** The SSE upstream the head falls back to: one round that answers in text and completes. */
private class SseAnswerUpstream {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/responses") { exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                listOf(
                    """{"type":"response.output_item.added","output_index":0,""" +
                        """"item":{"type":"message","id":"answer"}}""",
                    """{"type":"response.output_text.delta","output_index":0,"delta":"SSE ANSWER"}""",
                    """{"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"answer"}}""",
                    """{"type":"response.completed","response":{"id":"answer-response","status":"completed",""" +
                        """"output":[],"usage":{"input_tokens":11,"output_tokens":3}}}""",
                ).forEach { output.write("data: $it\n\n".toByteArray()) }
            }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    fun close() {
        server.stop(0)
    }
}
