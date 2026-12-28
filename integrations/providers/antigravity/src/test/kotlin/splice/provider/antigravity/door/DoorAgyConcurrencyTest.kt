package splice.provider.antigravity.door

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class DoorAgyConcurrencyTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `bridge buffers late tool calls on prompt mailbox across pause and fails them on prompt replacement`() =
        runBlocking {
            val client = HttpClient.newHttpClient()
            val toolDef = AnthropicToolDef("lookup_price", "Lookup ticker", buildJsonObject { put("type", "object") })
            DoorToolBridge().use { bridge ->
                bridge.setTools(listOf(toolDef))
                val mailbox1 = requireNotNull(bridge.openPrompt())
                val call1 = async(Dispatchers.IO) { postToolCall(client, bridge, "lookup_price", "NVDA") }
                val received1 = withTimeout(WAIT_MS) { mailbox1.calls.receive() }
                assertTrue(bridge.isCallPending(mailbox1, received1.id))

                val call2 = async(Dispatchers.IO) { postToolCall(client, bridge, "lookup_price", "AMD") }
                val received2 = withTimeout(WAIT_MS) { mailbox1.calls.receive() }
                assertTrue(bridge.matchesAll(mailbox1, listOf(textResult(received2.id, ""))))

                assertEquals(1, bridge.supplyResults(mailbox1, listOf(textResult(received1.id, "$142"))))
                assertFalse(bridge.isCallPending(mailbox1, received1.id))
                assertTrue(withTimeout(WAIT_MS) { call1.await() }.contains("$142"))
                assertTrue(call2.isActive)

                val mailbox2 = requireNotNull(bridge.openPrompt())
                val replacedBody = withTimeout(WAIT_MS) { call2.await() }
                assertTrue(replacedBody.contains("replaced by new prompt"), replacedBody)
                assertFalse(bridge.matchesAll(mailbox2, listOf(textResult(received2.id, ""))))

                bridge.endPrompt(mailbox1, "stale end")
                val call3 = async(Dispatchers.IO) { postToolCall(client, bridge, "lookup_price", "INTC") }
                val received3 = withTimeout(WAIT_MS) { mailbox2.calls.receive() }
                assertEquals(1, bridge.supplyResults(mailbox2, listOf(textResult(received3.id, "$30"))))
                assertTrue(withTimeout(WAIT_MS) { call3.await() }.contains("$30"))

                bridge.endPrompt(mailbox2, "done")
                val rejected = async(Dispatchers.IO) { postToolCall(client, bridge, "lookup_price", "MSFT") }
                assertTrue(withTimeout(WAIT_MS) { rejected.await() }.contains("No active chat turn"))
            }
        }

    @Test
    fun `late parallel tool call after pause window is delivered on follow-up turn without error or hang`() =
        runBlocking {
            val gate = TestGate()
            try {
                val scriptBody = DoorTestFixtures.lateParallelScript(gate.port, tempDir)
                val script = DoorTestFixtures.writeScript(tempDir, scriptBody)
                val tools = DoorTestFixtures.lookupPriceTools()
                AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
                    val sink1 = RecordingSink()
                    val res1 = engine.serve(DoorTestFixtures.toolRequest(tools, "prices"), "gem-4-neon", sink1)
                    assertTrue(res1 is DoorAgyTurnResult.Completed && res1.hasToolUse, "$res1")
                    val first = sink1.tools.single()

                    gate.release()
                    withTimeout(WAIT_MS) { gate.reached("call2-sent").await() }

                    val sink2 = RecordingSink()
                    val req2 = DoorTestFixtures.toolFollowUp(tools, "prices", listOf(first), listOf("$142.50"))
                    val res2 = withTimeout(WAIT_MS) { engine.serve(req2, "gem-4-neon", sink2) }
                    assertTrue(res2 is DoorAgyTurnResult.Completed && res2.hasToolUse, "expected call2: $res2")
                    val second = sink2.tools.single()
                    assertEquals("""{"symbol":"AMD"}""", second.third)

                    val sink3 = RecordingSink()
                    val req3 = DoorTestFixtures.toolFollowUp(
                        tools,
                        "prices",
                        listOf(first, second),
                        listOf("$142.50", "$180.00"),
                    )
                    val res3 = withTimeout(WAIT_MS) { engine.serve(req3, "gem-4-neon", sink3) }
                    assertEquals(DoorAgyTurnResult.Completed(false, false, 20, 12), res3)
                    assertEquals(listOf("NVDA=$142.50 AMD=$180.00"), sink3.text)
                }
            } finally {
                gate.close()
            }
        }

    @Test
    fun `split callbacks release the reader and attach a correction once despite repeated results`() = runBlocking {
        TestGate().use { gate ->
            val script = DoorTestFixtures.writeScript(tempDir, DoorTestFixtures.lateParallelScript(gate.port, tempDir))
            val tools = DoorTestFixtures.lookupPriceTools()
            val model = "gem-4-neon"
            val start = DoorTestFixtures.toolRequest(tools, "prices")
            AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
                val first = RecordingSink()
                val together = object : DoorAgySink by first {
                    override suspend fun onToolUse(id: String, name: String, inputJson: String) {
                        first.onToolUse(id, name, inputJson)
                        gate.release()
                        withTimeout(WAIT_MS) { gate.reached("call2-sent").await() }
                    }
                }
                engine.serve(start, model, together)
                assertEquals(2, first.tools.size)
                val (a, b) = first.tools
                val one = DoorTestFixtures.toolFollowUp(tools, "prices", first.tools, listOf("first"))
                val partial = RecordingSink()
                withTimeout(WAIT_MS) { engine.serve(one, model, partial) }
                assertTrue(b.first in partial.text.single())
                assertTrue(partial.tools.isEmpty())
                val two = DoorTestFixtures.toolFollowUp(
                    tools,
                    "prices",
                    listOf(b, b, a),
                    listOf("second", "duplicate", "old"),
                    correction = "switch currency",
                )
                val answer = withTimeout(WAIT_MS) { engine.serve(two, model, RecordingSink()) }
                assertEquals(DoorAgyTurnResult.Completed(false, false, 20, 12), answer)
                val content = Files.readString(tempDir.resolve("res2.json"))
                val items = Json.parseToJsonElement(content).jsonObject.getValue("result").jsonObject
                    .getValue("content").jsonArray.map { it.jsonObject }
                val texts = items.mapNotNull { it["text"]?.jsonPrimitive?.content }
                assertEquals("second", texts.first())
                assertEquals(listOf("switch currency"), texts.drop(2))
                assertEquals("SU1BR0U=", items.last().getValue("data").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `an expired client call releases its pause and preserves uncertain work on the next user turn`() = runBlocking {
        val model = "gem-4-neon"
        val tools = DoorTestFixtures.lookupPriceTools()
        val request = DoorTestFixtures.toolRequest(tools, "prices")
        val journal = DoorToolJournal(tempDir)
        journal.open(DoorAgyRequestParser.parse(request, model))
        val abandoned = CompletableDeferred<PromptMailbox>()
        DoorToolBridge(waitMs = 1000, abandoned = { abandoned.complete(it) }).use { bridge ->
            bridge.setTools(listOf(AnthropicToolDef("lookup_price", "Lookup ticker", JsonObject(emptyMap()))))
            val mailbox = requireNotNull(bridge.openPrompt())
            val client = HttpClient.newHttpClient()
            val call = async(Dispatchers.IO) { postToolCall(client, bridge, "lookup_price", "NVDA") }
            val asked = withTimeout(WAIT_MS) { mailbox.calls.receive() }
            journal.begin(asked)
            assertTrue(bridge.offerToDesktop(mailbox, asked.id))
            val steer = DoorTestFixtures.followUpWithTool(tools, "prices", "running", "also report in euros")
            journal.queue(DoorAgyRequestParser.parse(steer, model))
            val outcome = withTimeout(WAIT_MS) { call.await() }
            assertTrue("timed out waiting for client tool result" in outcome)
            assertTrue(withTimeout(WAIT_MS) { abandoned.await() } === mailbox)
            assertTrue(bridge.outstanding(mailbox).isEmpty())
            val next = DoorTestFixtures.followUpWithTool(tools, "prices", "running", "continue")
            val ask = DoorAgyRequestParser.parse(next, model)
            val replacement = DoorToolJournal(tempDir)
            replacement.open(ask)
            assertTrue("also report in euros" in replacement.replay(ask).latestUserContent.toString())
            assertTrue(asked.id in replacement.uncertainty().orEmpty())
            assertTrue(replacement.begin(asked.copy(id = "retry"))?.isError == true)
            replacement.finish(listOf(textResult(asked.id, "late result")))
            assertEquals(listOf(DoorToolRpc.text("late result")), replacement.begin(asked)?.content)
        }
    }

    @Test
    fun `close racing in-flight prompt turn fails cleanly and terminates child process`() = runBlocking {
        val gate = TestGate()
        val pidFile = tempDir.resolve("close-prompt.pid")
        try {
            val script = DoorTestFixtures.writeScript(tempDir, DoorTestFixtures.blockedToolScript(gate.port, pidFile))
            val engine = AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString()))
            val req = DoorTestFixtures.toolRequest(DoorTestFixtures.lookupPriceTools(), "hold")
            val turn = async(Dispatchers.IO) { engine.serve(req, "gem-4-neon", RecordingSink()) }
            withTimeout(WAIT_MS) { gate.reached("entered").await() }
            engine.close()

            val outcome = withTimeout(WAIT_MS) { turn.await() }
            assertTrue(outcome is DoorAgyTurnResult.Failed && "closed" in outcome.message, "$outcome")
            DoorTestFixtures.assertProcessExited(pidFile)

            val afterClose = engine.serve(DoorTestFixtures.chatRequest("after"), "gem-4-neon", RecordingSink())
            assertTrue(afterClose is DoorAgyTurnResult.Failed && "closed" in afterClose.message, "$afterClose")
        } finally {
            gate.close()
        }
    }

    @Test
    fun `close racing session open fails cleanly without hanging or leaking process`() = runBlocking {
        val initializing = TestGate()
        val child = tempDir.resolve("cancel-open.pid")
        try {
            val blocked = DoorTestFixtures.blockedOpenScript(initializing.port, child)
            val agy = listOf(DoorTestFixtures.writeScript(tempDir, blocked).toString())
            AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = agy).use { engine ->
                val request = async(Dispatchers.IO) {
                    engine.serve(DoorTestFixtures.chatRequest("opening"), "gem-4-neon", RecordingSink())
                }
                withTimeout(WAIT_MS) { initializing.reached("in-open").await() }
                request.cancelAndJoin()
                DoorTestFixtures.assertProcessExited(child)
            }
        } finally {
            initializing.close()
        }

        val gate = TestGate()
        val pidFile = tempDir.resolve("close-open.pid")
        try {
            val script = DoorTestFixtures.writeScript(tempDir, DoorTestFixtures.blockedOpenScript(gate.port, pidFile))
            val engine = AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString()))
            val turn = async(Dispatchers.IO) {
                engine.serve(DoorTestFixtures.chatRequest("opening"), "gem-4-neon", RecordingSink())
            }
            withTimeout(WAIT_MS) { gate.reached("in-open").await() }
            engine.close()

            val outcome = withTimeout(WAIT_MS) { turn.await() }
            assertTrue(outcome is DoorAgyTurnResult.Failed && "closed" in outcome.message, "$outcome")
            DoorTestFixtures.assertProcessExited(pidFile)
        } finally {
            gate.close()
        }
    }

    @Test
    fun `close during pauseForTools returns failed instead of tool_use completion`() = runBlocking {
        val gate = TestGate()
        val pidFile = tempDir.resolve("close-pause.pid")
        try {
            val script = DoorTestFixtures.writeScript(tempDir, DoorTestFixtures.blockedToolScript(gate.port, pidFile))
            val engine = AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString()))
            val toolArrived = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val sink = PausingSink(toolArrived, allowReturn)
            val req = DoorTestFixtures.toolRequest(DoorTestFixtures.lookupPriceTools(), "pause-close")
            val turn = async(Dispatchers.IO) { engine.serve(req, "gem-4-neon", sink) }
            withTimeout(WAIT_MS) { toolArrived.await() }
            engine.close()
            allowReturn.complete(Unit)

            val outcome = withTimeout(WAIT_MS) { turn.await() }
            assertTrue(outcome is DoorAgyTurnResult.Failed && "closed" in outcome.message, "$outcome")
            DoorTestFixtures.assertProcessExited(pidFile)
        } finally {
            gate.close()
        }
    }

    @Test
    fun `pool queues behind active session when full without evicting it and serves next conversation once idle`() =
        runBlocking {
            val gate = TestGate()
            try {
                val script = DoorTestFixtures.writeScript(tempDir, DoorTestFixtures.gatedPromptScript(gate.port))
                AntigravityDoorEngine(
                    scope = this,
                    io = Dispatchers.IO,
                    log = LogSink {},
                    agy = listOf(script.toString()),
                    maxSessions = 1,
                ).use { engine ->
                    val activeTurn = async(Dispatchers.IO) {
                        engine.serve(DoorTestFixtures.chatRequest("conv-1"), "gem-4-neon", RecordingSink())
                    }
                    withTimeout(WAIT_MS) { gate.reached("entered").await() }

                    val queuedTurn = async(Dispatchers.IO) {
                        engine.serve(DoorTestFixtures.chatRequest("conv-2"), "gem-4-neon", RecordingSink())
                    }
                    assertFalse(queuedTurn.isCompleted, "queued turn waits while single slot is in flight")

                    gate.release()
                    val done = DoorAgyTurnResult.Completed(false, false, 10, 5)
                    assertEquals(done, withTimeout(WAIT_MS) { activeTurn.await() })
                    assertEquals(done, withTimeout(WAIT_MS) { queuedTurn.await() })
                }
            } finally {
                gate.close()
            }
        }

    @Test
    fun `idle ttl eviction skips active session whose turn outlived idleTtlMs`() = runBlocking {
        val gate = TestGate()
        val now = AtomicLong(1_000L)
        try {
            val script = DoorTestFixtures.writeScript(tempDir, DoorTestFixtures.gatedPromptScript(gate.port))
            AntigravityDoorEngine(
                scope = this,
                io = Dispatchers.IO,
                log = LogSink {},
                agy = listOf(script.toString()),
                maxSessions = 2,
                idleTtlMs = 500L,
                clock = WallClock { now.get() },
            ).use { engine ->
                val activeTurn = async(Dispatchers.IO) {
                    engine.serve(DoorTestFixtures.chatRequest("conv-old"), "gem-4-neon", RecordingSink())
                }
                withTimeout(WAIT_MS) { gate.reached("entered").await() }
                now.addAndGet(10_000L)

                val done = DoorAgyTurnResult.Completed(false, false, 10, 5)
                val second = engine.serve(DoorTestFixtures.chatRequest("conv-new"), "gem-4-neon", RecordingSink())
                assertEquals(done, second)
                gate.release()
                assertEquals(done, withTimeout(WAIT_MS) { activeTurn.await() })
            }
        } finally {
            gate.close()
        }
    }

    @Test
    fun `a second request for the same conversation starts only after its owner finishes`() = runBlocking {
        val gate = TestGate()
        val starts = tempDir.resolve("replace-starts.log")
        try {
            val script = DoorTestFixtures.writeScript(tempDir, DoorTestFixtures.gatedCountingScript(gate.port, starts))
            val alpha = DoorTestFixtures.singleTool("alpha")
            val beta = DoorTestFixtures.singleTool("beta")
            AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
                val first = async(Dispatchers.IO) {
                    val req = DoorTestFixtures.toolRequest(alpha, "same-chat")
                    engine.serve(req, "gem-4-neon", RecordingSink(), sessionHint = "s1")
                }
                withTimeout(WAIT_MS) { gate.reached("entered-1").await() }

                val second = async(Dispatchers.IO) {
                    val req = DoorTestFixtures.toolRequest(beta, "same-chat")
                    engine.serve(req, "gem-4-neon", RecordingSink(), sessionHint = "s1")
                }
                assertFalse(gate.reached("entered-2").isCompleted)
                gate.release()
                withTimeout(WAIT_MS) { gate.reached("entered-2").await() }

                val done = DoorAgyTurnResult.Completed(false, false, 10, 5)
                assertEquals(done, withTimeout(WAIT_MS) { first.await() })
                assertEquals(done, withTimeout(WAIT_MS) { second.await() })

                val thirdReq = DoorTestFixtures.followUpWithTool(beta, "same-chat", "ok", "follow-up")
                assertEquals(done, engine.serve(thirdReq, "gem-4-neon", RecordingSink(), sessionHint = "s1"))
                assertEquals(2, Files.readAllLines(starts).size)
            }
        } finally {
            gate.close()
        }
    }

    @Test
    fun `concurrent serve racing pool close never succeeds after close or leaks child process`() = runBlocking {
        val gate = TestGate()
        val pidFile = tempDir.resolve("race-pool.pid")
        try {
            val script = DoorTestFixtures.writeScript(tempDir, DoorTestFixtures.blockedToolScript(gate.port, pidFile))
            val engine = AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString()))
            val req = DoorTestFixtures.toolRequest(DoorTestFixtures.lookupPriceTools(), "race-1")
            val active = async(Dispatchers.IO) { engine.serve(req, "gem-4-neon", RecordingSink()) }
            withTimeout(WAIT_MS) { gate.reached("entered").await() }

            val closer = async(Dispatchers.IO) { engine.close() }
            val racer = async(Dispatchers.IO) {
                engine.serve(DoorTestFixtures.chatRequest("race-2"), "gem-4-neon", RecordingSink())
            }
            withTimeout(WAIT_MS) { closer.await() }
            assertTrue(withTimeout(WAIT_MS) { active.await() } is DoorAgyTurnResult.Failed)
            assertTrue(withTimeout(WAIT_MS) { racer.await() } is DoorAgyTurnResult.Failed)
            DoorTestFixtures.assertProcessExited(pidFile)
        } finally {
            gate.close()
        }
    }

    @Test
    fun `an image a tool returned reaches agy as an image, never as base64 text`() = runBlocking {
        val request = Json.parseToJsonElement(
            """{"messages":[{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":[""" +
                """{"type":"text","text":"the page"},""" +
                """{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"SU1BR0U="}},""" +
                """{"type":"document","source":{"type":"base64","media_type":"application/pdf","data":"UERG"}}]}]}]}""",
        ).jsonObject
        val returned = DoorAgyRequestParser.parse(request, "gem-4-neon").trailingToolResults.single()
        DoorToolBridge().use { bridge ->
            bridge.setTools(listOf(AnthropicToolDef("lookup_price", "Lookup ticker", JsonObject(emptyMap()))))
            val mailbox = requireNotNull(bridge.openPrompt())
            val client = HttpClient.newHttpClient()
            val call = async(Dispatchers.IO) { postToolCall(client, bridge, "lookup_price", "NVDA") }
            val asked = withTimeout(WAIT_MS) { mailbox.calls.receive() }
            bridge.supplyResults(mailbox, listOf(returned.copy(toolUseId = asked.id)))
            val content = Json.parseToJsonElement(withTimeout(WAIT_MS) { call.await() }).jsonObject
                .getValue("result").jsonObject.getValue("content").jsonArray.map { it.jsonObject }
            assertEquals(listOf("text", "image", "text"), content.map { it.getValue("type").jsonPrimitive.content })
            assertEquals("SU1BR0U=", content[1].getValue("data").jsonPrimitive.content)
            assertEquals("image/jpeg", content[1].getValue("mimeType").jsonPrimitive.content)
            val note = content[2].getValue("text").jsonPrimitive.content
            assertTrue("document" in note && "UERG" !in note, note)
        }
    }

    @Test
    fun `a message sent while agy works reaches it with the tool result it waits on`() = runBlocking {
        val request = Json.parseToJsonElement(
            """{"messages":[{"role":"user","content":[{"type":"tool_result","tool_use_id":"first","content":"one"},""" +
                """{"type":"tool_result","tool_use_id":"second","content":"$142.50"},""" +
                """{"type":"text","text":"check AMD too"}]}]}""",
        ).jsonObject
        val (first, second) = DoorAgyRequestParser.parse(request, "gem-4-neon").pendingResults(setOf("first", "second"))
        assertEquals(listOf(DoorToolRpc.text("one")), first.content)
        DoorToolBridge().use { bridge ->
            bridge.setTools(listOf(AnthropicToolDef("lookup_price", "Lookup ticker", JsonObject(emptyMap()))))
            val mailbox = requireNotNull(bridge.openPrompt())
            val client = HttpClient.newHttpClient()
            val call = async(Dispatchers.IO) { postToolCall(client, bridge, "lookup_price", "NVDA") }
            val asked = withTimeout(WAIT_MS) { mailbox.calls.receive() }
            val answer = listOf(second.copy(toolUseId = asked.id))
            assertTrue(bridge.matchesAll(mailbox, answer), "the call agy waits on is answered, not replaced")
            val resume = tempDir.resolve("receipts-test")
            val ask = DoorAgyRequestParser.parse(request, "gem-4-neon")
            val steer = Json.parseToJsonElement(
                """{"messages":[{"role":"user","content":"and report in euros"}]}""",
            ).jsonObject
            val journal = DoorToolJournal(resume)
            journal.open(ask)
            assertTrue(journal.begin(asked) == null)
            journal.queue(DoorAgyRequestParser.parse(steer, "gem-4-neon"))
            val restart = DoorToolJournal(resume)
            restart.open(ask)
            repeat(2) { assertTrue(restart.begin(asked.copy(id = "retry-$it"))?.isError == true) }
            restart.finish(answer)
            assertEquals(second.content, restart.begin(asked.copy(id = "known"))?.content)
            assertEquals(1, bridge.supplyResults(mailbox, restart.withMessages(answer)))
            restart.markMessagesSupplied()
            assertEquals(answer, restart.withMessages(answer))
            val said = Json.parseToJsonElement(withTimeout(WAIT_MS) { call.await() }).jsonObject
                .getValue("result").jsonObject.getValue("content").jsonArray
                .map { it.jsonObject.getValue("text").jsonPrimitive.content }
            assertEquals("$142.50", said.first())
            assertTrue("check AMD too" in said)
            assertEquals("and report in euros", said.last())
        }
    }

    private fun textResult(id: String, text: String) =
        BridgedToolResult(id, listOf(DoorToolRpc.text(text)), isError = false)

    private fun postToolCall(client: HttpClient, bridge: DoorToolBridge, name: String, symbol: String): String {
        val spec = bridge.acpServerSpec()
        val url = spec.getValue("url").jsonPrimitive.content
        val auth = spec.getValue("headers").jsonArray.first().jsonObject.getValue("value").jsonPrimitive.content
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            putJsonObject("params") {
                put("name", name)
                putJsonObject("arguments") { put("symbol", symbol) }
            }
        }
        val req = HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", auth)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
            .build()
        return client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body()
    }

    private class PausingSink(
        private val arrived: CompletableDeferred<Unit>,
        private val release: CompletableDeferred<Unit>,
    ) : DoorAgySink {
        override suspend fun onThinking(text: String) = Unit

        override suspend fun onText(text: String) = Unit

        override suspend fun onToolUse(id: String, name: String, inputJson: String) {
            arrived.complete(Unit)
            withTimeout(WAIT_MS) { release.await() }
        }
    }

    private class RecordingSink : DoorAgySink {
        val thinking = mutableListOf<String>()
        val text = mutableListOf<String>()
        val tools = mutableListOf<Triple<String, String, String>>()

        override suspend fun onThinking(text: String) {
            thinking += text
        }

        override suspend fun onText(text: String) {
            this.text += text
        }

        override suspend fun onToolUse(id: String, name: String, inputJson: String) {
            tools += Triple(id, name, inputJson)
        }
    }

    private class TestGate : AutoCloseable {
        private val releaseDeferred = CompletableDeferred<Unit>()
        private val signals = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/signal/") { exchange ->
                val key = exchange.requestURI.path.removePrefix("/signal/")
                reached(key).complete(Unit)
                exchange.sendResponseHeaders(HTTP_OK, 0)
                exchange.close()
            }
            createContext("/wait") { exchange ->
                runBlocking { withTimeout(WAIT_MS) { releaseDeferred.await() } }
                exchange.sendResponseHeaders(HTTP_OK, 0)
                exchange.close()
            }
            executor = this@TestGate.executor
            start()
        }

        val port: Int get() = server.address.port

        fun reached(key: String): CompletableDeferred<Unit> =
            signals.computeIfAbsent(key) { CompletableDeferred() }

        fun release() {
            releaseDeferred.complete(Unit)
        }

        override fun close() {
            releaseDeferred.complete(Unit)
            server.stop(0)
            executor.shutdownNow()
        }
    }
}

private object DoorTestFixtures {
    fun assertProcessExited(pidFile: Path) {
        val deadline = System.nanoTime() + WAIT_MS * 1_000_000L
        while (!Files.exists(pidFile) && System.nanoTime() < deadline) {
            Thread.onSpinWait()
        }
        assertTrue(Files.exists(pidFile), "pid file $pidFile should have been written")
        val pid = Files.readString(pidFile).trim().toLong()
        var handle = ProcessHandle.of(pid).orElse(null)
        while (handle?.isAlive == true && System.nanoTime() < deadline) {
            Thread.onSpinWait()
            handle = ProcessHandle.of(pid).orElse(null)
        }
        assertFalse(handle?.isAlive == true, "child process $pid should have exited after close()")
    }

    fun singleTool(name: String): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("name", name)
                putJsonObject("input_schema") { put("type", "object") }
            },
        )
    }

    fun lookupPriceTools(): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("name", "lookup_price")
                put("description", "Lookup a ticker price")
                putJsonObject("input_schema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("symbol") { put("type", "string") }
                    }
                }
            },
        )
    }

    fun chatRequest(text: String): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", text) })
        }
    }

    fun toolRequest(tools: JsonArray, text: String): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", text) })
        }
    }

    fun followUpWithTool(tools: JsonArray, first: String, reply: String, next: String): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", first) })
            add(buildJsonObject { put("role", "assistant"); put("content", reply) })
            add(buildJsonObject { put("role", "user"); put("content", next) })
        }
    }

    fun toolFollowUp(
        tools: JsonArray,
        firstUser: String,
        calls: List<Triple<String, String, String>>,
        results: List<String>,
        correction: String? = null,
    ): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", firstUser) })
            add(
                buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") {
                        calls.forEach { (id, name, input) ->
                            add(
                                buildJsonObject {
                                    put("type", "tool_use")
                                    put("id", id)
                                    put("name", name)
                                    put("input", Json.parseToJsonElement(input))
                                },
                            )
                        }
                    }
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        calls.zip(results).forEach { (call, result) ->
                            add(
                                buildJsonObject {
                                    put("type", "tool_result")
                                    put("tool_use_id", call.first)
                                    put("content", result)
                                },
                            )
                        }
                        if (correction != null) {
                            add(DoorToolRpc.text(correction))
                            add(
                                buildJsonObject {
                                    put("type", "image")
                                    putJsonObject("source") {
                                        put("type", "base64")
                                        put("media_type", "image/jpeg")
                                        put("data", "SU1BR0U=")
                                    }
                                },
                            )
                        }
                    }
                },
            )
        }
    }

    fun writeScript(dir: Path, script: String): Path {
        val file = dir.resolve("fake-agy-${System.nanoTime()}.sh")
        Files.writeString(file, script + "\n")
        file.toFile().setExecutable(true)
        return file
    }

    fun lateParallelScript(gatePort: Int, dir: Path): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        mcp_url=""
        mcp_auth=""
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            mcp_url=${'$'}(echo "${'$'}line" | sed -n 's/.*"url":"\([^"]*\)".*/\1/p')
            mcp_auth=${'$'}(echo "${'$'}line" | sed -n 's/.*"value":"\(Bearer [^"]*\)".*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-late\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            res1="$dir/res1.json"
            res2="$dir/res2.json"
            curl -sS -X POST "${'$'}mcp_url" -H "Authorization: ${'$'}mcp_auth" -H "Content-Type: application/json" -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"lookup_price","arguments":{"symbol":"NVDA"}}}' > "${'$'}res1" &
            p1=${'$'}!
            curl -sS "http://127.0.0.1:$gatePort/wait" > /dev/null
            # Written to the socket before the signal: a background curl may not have started when the 40 ms batch ends.
            body='{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"lookup_price","arguments":{"symbol":"AMD"}}}'
            address=${'$'}{mcp_url#http://}
            host=${'$'}{address%%/*}
            exec 3<>"/dev/tcp/${'$'}{host%:*}/${'$'}{host#*:}"
            printf 'POST /%s HTTP/1.0\r\nHost: %s\r\nAuthorization: %s\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n%s' "${'$'}{address#*/}" "${'$'}host" "${'$'}mcp_auth" "${'$'}{#body}" "${'$'}body" >&3
            sed '1,/^.${'$'}/d' <&3 > "${'$'}res2" &
            p2=${'$'}!
            curl -sS "http://127.0.0.1:$gatePort/signal/call2-sent" > /dev/null
            wait "${'$'}p1" "${'$'}p2"
            v1=${'$'}(sed -n 's/.*"text":"\([^"]*\)".*/\1/p' "${'$'}res1")
            v2=${'$'}(sed -n 's/.*"text":"\([^"]*\)".*/\1/p' "${'$'}res2")
            echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-late\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"NVDA=${'$'}v1 AMD=${'$'}v2\"}}}}"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":20,\"outputTokens\":12}}}"
          fi
        done
    """.trimIndent()

    fun blockedToolScript(gatePort: Int, pidFile: Path): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        echo "${'$'}${'$'}" > "$pidFile"
        mcp_url=""
        mcp_auth=""
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            mcp_url=${'$'}(echo "${'$'}line" | sed -n 's/.*"url":"\([^"]*\)".*/\1/p')
            mcp_auth=${'$'}(echo "${'$'}line" | sed -n 's/.*"value":"\(Bearer [^"]*\)".*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-blk\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            curl -sS "http://127.0.0.1:$gatePort/signal/entered" > /dev/null
            curl -sS -X POST "${'$'}mcp_url" -H "Authorization: ${'$'}mcp_auth" -H "Content-Type: application/json" -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"lookup_price","arguments":{"symbol":"NVDA"}}}' > /dev/null || true
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
          fi
        done
    """.trimIndent()

    fun blockedOpenScript(gatePort: Int, pidFile: Path): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        echo "${'$'}${'$'}" > "$pidFile"
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            curl -sS "http://127.0.0.1:$gatePort/signal/in-open" > /dev/null
            cat > /dev/null
          fi
        done
    """.trimIndent()

    fun gatedPromptScript(gatePort: Int): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-gate\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            if [[ "${'$'}line" == *'"conv-1"'* || "${'$'}line" == *'"conv-old"'* ]]; then
              curl -sS "http://127.0.0.1:$gatePort/signal/entered" > /dev/null
              curl -sS "http://127.0.0.1:$gatePort/wait" > /dev/null
            fi
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
          fi
        done
    """.trimIndent()

    fun gatedCountingScript(gatePort: Int, countFile: Path): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        session_num=0
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            echo "start" >> "$countFile"
            session_num=${'$'}(wc -l < "$countFile" | tr -d '[:space:]')
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-${'$'}session_num\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            curl -sS "http://127.0.0.1:$gatePort/signal/entered-${'$'}session_num" > /dev/null
            if [[ "${'$'}session_num" -eq 1 ]]; then
              curl -sS "http://127.0.0.1:$gatePort/wait" > /dev/null
            fi
            echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-${'$'}session_num\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"ok\"}}}}"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
          fi
        done
    """.trimIndent()
}

private const val WAIT_MS = 10_000L
private const val HTTP_OK = 200
