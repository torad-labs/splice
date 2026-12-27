package splice.codemode.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.clientscripts.CLIENT_SCRIPT_TOOL
import splice.codemode.bridge.clientscripts.ClientScriptRequest
import splice.codemode.bridge.clientscripts.ClientScriptResult
import splice.core.client.AgentConversationKey
import splice.core.parse.AnthropicParse
import splice.core.turn.GatewayCustomCall
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.util.JsonScalars
import splice.dialect.responses.request.ResponsesToolResultMedia
import splice.upstream.BuiltTurn
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeNotification
import splice.upstream.codemode.NativeCodeModeOptions
import splice.upstream.failure.CodeModeCapacityException
import java.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** A client that lists the script tool runs GPT's scripts itself; every other client keeps the parked path. */
class ClientScriptsTest : CodeModeBridgeTestSupport() {
    @Test
    fun `a script reaches the client as one tool call and its tool calls never do`() = runTest {
        val client = Client(Engine(CodeModeStep.Calls(listOf(call("n1", "Read"))), CodeModeStep.Completed("42")))
        val round = client.round(exec("c1", "text(await tools.Read({}))"))

        assertTrue(round.outcome.hasToolUse)
        assertTrue(round.outcome.handoffs.customCalls.isEmpty())
        val sent = round.sink.tools.single()
        assertEquals(CLIENT_SCRIPT_TOOL, sent.name)
        val input = Json.parseToJsonElement(sent.args.toString()).jsonObject
        assertEquals("text(await tools.Read({}))", JsonScalars.str(input, "source"))

        val run = JsonScalars.str(input, "run").orEmpty()
        val step = checkNotNull(client.scripts.step(run, ClientScriptRequest()))
        assertEquals(listOf("Read"), step.calls.map { it.name })
        client.scripts.step(run, ClientScriptRequest(results = listOf(ClientScriptResult("n1", "file text"))))
        val done = checkNotNull(client.scripts.step(run, ClientScriptRequest()))

        assertEquals("file text", client.engine.given.single().output)
        assertTrue(done.done.orEmpty().startsWith("Script completed"), done.done)
        assertTrue(done.done.orEmpty().endsWith("42"), done.done)
        assertEquals(done, client.scripts.step(run, ClientScriptRequest()), "a lost answer is given again")
    }

    @Test
    fun `the model reads the exact output of its own call, also after a restart`() = runTest {
        val content = listOf(
            buildJsonObject { put("type", "input_text"); put("text", "seen") },
            buildJsonObject {
                put("type", "input_image"); put("image_url", "data:image/png;base64,$ONE_PIXEL"); put("detail", "high")
            },
        )
        val client = Client(Engine(CodeModeStep.Completed("", content = content)))
        val sent = client.round(exec("c1", "image(x)")).sink.tools.single()
        client.scripts.step(run(sent.args.toString()), ClientScriptRequest())

        val history = history(sent, "what the client kept")
        val first = client.prepare(history = history).requestBody
        val restarted = Client(Engine()).prepare(history = history).requestBody

        val (asked, answered) = first.getValue("input").jsonArray.takeLast(2).map { it.jsonObject }
        assertEquals("custom_tool_call", JsonScalars.str(asked, "type"))
        assertEquals("exec", JsonScalars.str(asked, "name"))
        assertEquals("image(x)", JsonScalars.str(asked, "input"))
        assertEquals("c1", JsonScalars.str(asked, "call_id"))
        assertEquals("custom_tool_call_output", JsonScalars.str(answered, "type"))
        assertTrue("data:image/png;base64,$ONE_PIXEL" in answered.toString(), answered.toString())
        assertFalse("what the client kept" in answered.toString(), answered.toString())
        assertEquals(first, restarted)
    }

    @Test
    fun `an output the conversation keeps sending outlives a day, and one it dropped does not`() = runTest {
        val clock = MutableClock(System.currentTimeMillis())
        val client = Client(Engine(CodeModeStep.Completed("one"), CodeModeStep.Completed("two")), clock)
        val kept = history(client.ran(exec("c1", "text('one')")), CLIENT_COPY)
        val dropped = history(client.ran(exec("c2", "text('two')")), CLIENT_COPY)
        val sent = client.prepare(history = kept).requestBody

        for (hour in 1..30) {
            clock.now += 1.hours.inWholeMilliseconds
            // As a compaction does, the third hour leaves the second script out of the history from then on.
            client.prepare(history = if (hour < 3) kept + dropped else kept)
            client.scripts.sweep()
        }

        val restarted = Client(Engine(), clock)
        assertFalse(CLIENT_COPY in sent.toString(), sent.toString())
        assertEquals(sent, restarted.prepare(history = kept).requestBody)
        val expired = restarted.prepare(history = dropped).requestBody.getValue("input").jsonArray.last().jsonObject
        assertEquals(CLIENT_COPY, JsonScalars.str(expired, "output"))
    }

    @Test
    fun `an output last sent just before a restart is kept for a day from then`() = runTest {
        val clock = MutableClock(System.currentTimeMillis())
        val client = Client(Engine(CodeModeStep.Completed("one")), clock)
        val script = history(client.ran(exec("c1", "text('one')")), CLIENT_COPY)
        clock.now += 20.hours.inWholeMilliseconds
        val sent = client.prepare(history = script).requestBody
        client.handOver()
        client.end()

        clock.now += 20.hours.inWholeMilliseconds
        val restarted = Client(Engine(), clock)
        restarted.scripts.sweep()
        assertFalse(CLIENT_COPY in sent.toString(), sent.toString())
        assertEquals(sent, restarted.prepare(history = script).requestBody)
    }

    @Test
    fun `a daemon that ends after handing over leaves the next one's later use in place`() = runTest {
        val clock = MutableClock(System.currentTimeMillis())
        val client = Client(Engine(CodeModeStep.Completed("one")), clock)
        val script = history(client.ran(exec("c1", "text('one')")), CLIENT_COPY)
        val sent = client.prepare(history = script).requestBody
        client.handOver()
        clock.now += 2.hours.inWholeMilliseconds
        Client(Engine(), clock).prepare(history = script)
        client.end()

        clock.now += 23.hours.inWholeMilliseconds
        val restarted = Client(Engine(), clock)
        restarted.scripts.sweep()
        assertFalse(CLIENT_COPY in sent.toString(), sent.toString())
        assertEquals(sent, restarted.prepare(history = script).requestBody)
    }

    @Test
    fun `a call the person refused is answered in the client's words`() = runTest {
        val client = Client(Engine())
        val sent = client.round(exec("c1", "text(1)")).sink.tools.single()
        val input = client.prepare(history = history(sent, "The user refused this")).requestBody
            .getValue("input").jsonArray

        assertEquals("The user refused this", JsonScalars.str(input.last().jsonObject, "output"))
        assertEquals(0, client.engine.started)
    }

    @Test
    fun `the model is offered the same tools with and without the script tool`() {
        val with = Client(Engine()).prepare().requestBody
        val without = Client(Engine()).prepare(scriptTool = false).requestBody
        assertEquals(without, with)
        assertFalse("splice-scripts" in with.toString())
    }

    @Test
    fun `a client without the script tool, or with a parked script behind it, keeps the parked path`() = runTest {
        val parked = """{"role":"assistant","content":[{"type":"tool_use","id":"toolu_splice_x","name":"Read",""" +
            """"input":{}}]},{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_splice_x",""" +
            """"content":"old"}]}"""
        for ((scriptTool, messages) in listOf(false to "", true to parked)) {
            val client = Client(Engine(CodeModeStep.Calls(listOf(call("n1", "Read")))))
            val round = client.round(exec("c1", "x"), scriptTool, messages)
            assertEquals(listOf("Read"), round.sink.tools.map { it.name })
        }
    }

    @Test
    fun `a yielded script is read on by wait, and an unknown cell says so`() = runTest {
        val client = Client(Engine(CodeModeStep.Yielded("stable", "first"), CodeModeStep.Completed("second")))
        val running = client.finish(exec("c1", "yield_control(); text('second')"))
        assertTrue(running.startsWith("Script running with cell ID stable"), running)
        assertTrue(running.endsWith("first"), running)

        val waited = client.finish(wait("c2", """{"cell_id":"stable"}"""))
        assertTrue(waited.startsWith("Script completed"), waited)
        assertTrue(waited.endsWith("second"), waited)

        val gone = client.finish(wait("c3", """{"cell_id":"stable"}"""))
        assertTrue("exec cell stable not found" in gone, gone)
        val wrong = client.finish(wait("c4", "not json"))
        assertTrue(wrong.isNotBlank())
        assertEquals(1, client.engine.started)
    }

    @Test
    fun `a call to a tool the model was not given is answered under its own name`() = runTest {
        val client = Client(Engine())
        val patch = GatewayCustomCall(
            "c1",
            "apply_patch",
            "*** Begin Patch",
            JsonObject(exec("c1", "*** Begin Patch").raw + buildJsonObject { put("name", "apply_patch") }),
        )
        val sent = client.round(patch).sink.tools.single()
        val answer = client.scripts.step(run(sent.args.toString()), ClientScriptRequest())?.done
        assertEquals("unsupported custom tool call: apply_patch", answer)
        assertEquals(0, client.engine.started)

        val input = client.prepare(history = history(sent, "kept")).requestBody.getValue("input").jsonArray
        val (asked, answered) = input.takeLast(2).map { it.jsonObject }
        assertEquals("apply_patch", JsonScalars.str(asked, "name"))
        assertEquals("*** Begin Patch", JsonScalars.str(asked, "input"))
        assertEquals("unsupported custom tool call: apply_patch", JsonScalars.str(answered, "output"))
    }

    @Test
    fun `a yield while a call still runs is not an answer`() = runTest {
        val client = Client(
            Engine(
                CodeModeStep.Calls(listOf(call("n1", "Read"), call("n2", "Read"))),
                CodeModeStep.Yielded("stable", "half"),
                CodeModeStep.Calls(listOf(call("n3", "Read"))),
                CodeModeStep.Completed("whole"),
            ),
        )
        val id = run(client.round(exec("c1", "x")).sink.tools.single().args.toString())
        val poll = ClientScriptRequest(delivery = "original")
        assertEquals(listOf("n1", "n2"), client.scripts.step(id, poll)?.calls?.map { it.id })
        client.scripts.step(id, ClientScriptRequest(results = listOf(ClientScriptResult("n1", "a"))))
        val reopened = checkNotNull(client.scripts.step(id, ClientScriptRequest(delivery = "new")))
        assertTrue(reopened.calls.isEmpty())
        assertTrue("Read (n2)" in reopened.done.orEmpty())
        val waiting = poll.copy(have = listOf("n2"))
        assertEquals(listOf("n3"), client.scripts.step(id, waiting)?.calls?.map { it.id })
        assertEquals(
            listOf("n3"),
            client.scripts.step(id, waiting)?.calls?.map { it.id },
            "a step whose answer was lost is sent again",
        )
        val both =
            listOf(ClientScriptResult("n2", "b"), ClientScriptResult("n3", "c"), ClientScriptResult("n1", "again"))
        client.scripts.step(id, ClientScriptRequest(results = both))
        val done = client.scripts.step(id, ClientScriptRequest())?.done.orEmpty()
        assertTrue(done.endsWith("half\nwhole"), done)
        assertEquals(listOf("a", "b", "c"), client.engine.given.map { it.output })
    }

    @Test
    fun `progress and images reach the model after the script's output`() = runTest {
        val engine = Engine(CodeModeStep.Calls(listOf(call("n1", "Read"))), CodeModeStep.Completed("ok"))
        val client = Client(engine)
        val sent = client.round(exec("c1", "x")).sink.tools.single()
        val id = run(sent.args.toString())
        client.scripts.step(id, ClientScriptRequest())
        engine.notify("halfway")
        val photo = Json.parseToJsonElement(
            """{"type":"image","source":{"type":"base64","media_type":"image/png","data":"$ONE_PIXEL"}}""",
        ).jsonObject
        client.scripts.step(id, ClientScriptRequest(results = listOf(ClientScriptResult("n1", media = listOf(photo)))))
        client.scripts.step(id, ClientScriptRequest())

        val input = client.prepare(history = history(sent, "ok")).requestBody.getValue("input").jsonArray
        val after = input.dropWhile { JsonScalars.str(it as? JsonObject, "type") != "custom_tool_call_output" }
        assertTrue(after[0].toString().contains("Script completed"))
        assertEquals("halfway", JsonScalars.str(after[1].jsonObject, "output"))
        assertEquals("c1", JsonScalars.str(after[1].jsonObject, "call_id"))
        assertTrue("tool_result n1" in after[2].toString(), after.toString())
    }

    @Test
    fun `a PDF a script reads reaches the model after the script's output, the same bytes later`() = runTest {
        val engine = Engine(CodeModeStep.Calls(listOf(call("n1", "Read"))), CodeModeStep.Completed("ok"))
        val client = Client(engine)
        val sent = client.ranReading(pdfAnswer())

        val first = client.prepare(history = history(sent, "ok")).requestBody
        val input = first.getValue("input").jsonArray
        val after = input.dropWhile { JsonScalars.str(it as? JsonObject, "type") != "custom_tool_call_output" }
        assertTrue("[document from tool_result n1]" in after[1].toString(), after.toString())
        assertTrue(""""file_data":"data:application/pdf;base64,$PDF"""" in after[1].toString(), after.toString())
        val read = engine.given.single().output
        assertTrue(read.startsWith("PDF file read[document from tool_result n1: application/pdf"), read)
        assertTrue("delivered to the model beside this script's output" in read, read)
        assertFalse(PDF in read, read)
        assertEquals(first, client.prepare(history = history(sent, "ok")).requestBody)
        assertEquals(first, Client(Engine()).prepare(history = history(sent, "ok")).requestBody)
    }

    @Test
    fun `a PDF a script reads for a provider that takes no files is named as left out`() = runTest {
        val engine = Engine(CodeModeStep.Calls(listOf(call("n1", "Read"))), CodeModeStep.Completed("ok"))
        val client = Client(engine, media = mediaWithoutFiles())
        val sent = client.ranReading(pdfAnswer())

        val request = client.prepare(history = history(sent, "ok")).requestBody.toString()
        assertTrue("omitted by" in request && "input_file unsupported by this backend" in request, request)
        assertFalse(PDF in request, request)
        val read = engine.given.single().output
        assertTrue("[document omitted by splice code-mode from tool_result n1" in read, read)
        assertTrue("input_file unsupported by this backend" in read, read)
    }

    @Test
    fun `a script that asks for more output than Codex records still gets Codex's limit`() = runTest {
        val engine = Engine(CodeModeStep.Calls(listOf(call("n1", "Read"))), CodeModeStep.Completed("o".repeat(80_000)))
        val client = Client(engine)
        val sent = client.round(exec("c1", "// @exec: {\"max_output_tokens\": 50000}\nx")).sink.tools.single()
        val id = run(sent.args.toString())
        client.scripts.step(id, ClientScriptRequest())
        engine.notify("n".repeat(80_000))
        client.scripts.step(id, ClientScriptRequest(results = listOf(ClientScriptResult("n1"))))
        client.scripts.step(id, ClientScriptRequest())

        val input = client.prepare(history = history(sent, "ok")).requestBody.getValue("input").jsonArray
        val after = input.dropWhile { JsonScalars.str(it as? JsonObject, "type") != "custom_tool_call_output" }
        val output = after[0].jsonObject.getValue("output").jsonArray
        val texts = output.map { JsonScalars.str(it.jsonObject, "text").orEmpty() }
        assertTrue(texts[1].contains(" tokens truncated…"), texts[1].take(80))
        assertTrue(texts.sumOf { it.length } in 47_900..48_100, texts.map { it.length }.toString())
        val half = "n".repeat(24_000)
        assertEquals("$half…8000 tokens truncated…$half", JsonScalars.str(after[1].jsonObject, "output"))
    }

    @Test
    fun `stopping the call ends the script, and a script this process never held is unknown`() = runTest {
        val client = Client(Engine(CodeModeStep.Calls(listOf(call("n1", "Read")))))
        val sent = client.round(exec("c1", "x")).sink.tools.single()
        val id = run(sent.args.toString())
        client.scripts.step(id, ClientScriptRequest())
        client.scripts.step(id, ClientScriptRequest(stop = true))
        assertTrue(client.engine.closed)
        val told = client.prepare(history = history(sent, "[Request interrupted by user]")).requestBody
        assertTrue("[Request interrupted by user]" in told.toString())
        assertNull(client.scripts.step("0f0f0f0f-0000-0000-0000-000000000000", ClientScriptRequest()))
    }

    @Test
    fun `a script that asks for no yield time polls the engine with pauses while its call runs`() = runTest {
        val engine = Engine(
            CodeModeStep.Calls(listOf(call("n1", "Read"))),
            CodeModeStep.Yielded("stable", ""),
            CodeModeStep.Yielded("stable", ""),
            CodeModeStep.Calls(listOf(call("n2", "Read"))),
        )
        val client = Client(engine)
        val sent = client.round(exec("c1", "// @exec: {\"yield_time_ms\": 0}\nx")).sink.tools.single()
        val id = run(sent.args.toString())
        client.scripts.step(id, ClientScriptRequest())
        client.scripts.step(id, ClientScriptRequest(have = listOf("n1")))
        assertEquals(listOf(0L, 250L, 250L, 250L), engine.windows)
    }

    @Test
    fun `an operator's interrupt ends the script the client runs, and its model reads that`() = runTest {
        val client = Client(Engine(CodeModeStep.Calls(listOf(call("n1", "Read")))))
        assertEquals(CodeModeInterruptOutcome.Unavailable, client.interrupt())
        val id = run(client.round(exec("c1", "x")).sink.tools.single().args.toString())
        client.scripts.step(id, ClientScriptRequest())

        val ended = CodeModeInterruptOutcome.Interrupted(listOf(CodeModeInterruptedCell("stable", true)))
        assertEquals(ended, client.interrupt())
        val done = client.scripts.step(id, ClientScriptRequest(have = listOf("n1")))?.done.orEmpty()
        assertTrue(done.startsWith("Script terminated"), done)
        assertEquals(CodeModeInterruptOutcome.Interrupted(emptyList()), client.interrupt())
    }

    @Test
    fun `an operator's interrupt ends a yielded script nobody reads`() = runTest {
        val client = Client(Engine(CodeModeStep.Yielded("stable", "first")))
        client.finish(exec("c1", "yield_control()"))

        val ended = CodeModeInterruptOutcome.Interrupted(listOf(CodeModeInterruptedCell("stable", true)))
        assertEquals(ended, client.interrupt())
        val gone = client.finish(wait("c2", """{"cell_id":"stable"}"""))
        assertTrue("exec cell stable not found" in gone, gone)
    }

    @Test
    fun `an operator's interrupt that meets the script's own yield leaves nothing to wait for`() = runTest {
        val engine = Engine()
        engine.cutOff = CodeModeStep.Yielded("stable", "first")
        val client = Client(engine)
        val id = run(client.round(exec("c1", "x")).sink.tools.single().args.toString())
        val reading = async { client.scripts.step(id, ClientScriptRequest())?.done.orEmpty() }
        while (engine.windows.isEmpty()) yield()

        client.interrupt()
        val told = reading.await()
        assertTrue(told.endsWith("first"), told)
        val gone = client.finish(wait("c2", """{"cell_id":"stable"}"""))
        assertTrue("exec cell stable not found" in gone, gone)
    }

    @Test
    fun `a yielded script gives its slot back once its session has ended`() = runTest {
        val clock = MutableClock(1_000)
        val client = Client(Engine(CodeModeStep.Yielded("stable", "first")), clock)
        client.finish(exec("c1", "yield_control()"))
        clock.now += 20.minutes.inWholeMilliseconds
        client.scripts.sweep()
        assertFalse(client.engine.closed)

        deadSessions += "session"
        client.scripts.sweep()
        assertTrue(client.engine.closed)
    }

    @Test
    fun `a yielded script gives its slot back once its client has exited and withdrawn its registration`() = runTest {
        exitedSessions["session"] = false
        val clock = MutableClock(1_000)
        val client = Client(Engine(CodeModeStep.Yielded("stable", "first")), clock)
        client.finish(exec("c1", "yield_control()"))
        clock.now += 20.minutes.inWholeMilliseconds
        client.scripts.sweep()
        assertFalse(client.engine.closed)

        exitedSessions["session"] = true
        client.scripts.sweep()
        assertTrue(client.engine.closed)
    }

    @Test
    fun `a client that still reads its script keeps its session, though its process looks gone`() = runTest {
        deadSessions += "session"
        val clock = MutableClock(1_000)
        val engine = Engine(CodeModeStep.Calls(listOf(call("n1", "Read"))), CodeModeStep.WaitingForResults(null))
        val client = Client(engine, clock)
        val id = run(client.round(exec("c1", "x")).sink.tools.single().args.toString())
        client.scripts.step(id, ClientScriptRequest())
        clock.now += 10.minutes.inWholeMilliseconds
        client.scripts.step(id, ClientScriptRequest(have = listOf("n1")))
        clock.now += 10.minutes.inWholeMilliseconds
        client.scripts.sweep()
        assertEquals(emptyList<String>(), engine.endedSessions)

        clock.now += 10.minutes.inWholeMilliseconds
        client.scripts.sweep()
        assertEquals(1, engine.endedSessions.size)
    }

    @Test
    fun `a yielded cell is reclaimed and a busy one lets a script wait or stop`() = runTest {
        verifyWaitingAndStop()
        val engine = Engine(CodeModeStep.Yielded("stable", "first"), CodeModeStep.Calls(listOf(call("n1", "Read"))))
        engine.oneSlot = true
        val client = Client(engine)
        client.finish(exec("c1", "yield_control()"))

        val parked = client.round(exec("c2", "x"), scriptTool = false)
        assertEquals(listOf("Read"), parked.sink.tools.map { it.name })
        assertEquals(2, engine.started)
        assertTrue(engine.closed)
    }

    private suspend fun verifyWaitingAndStop() {
        val engine = Engine(CodeModeStep.Completed("admitted"))
        engine.oneSlot = true
        engine.started = 1
        val client = Client(engine)
        val waiting = run(client.round(exec("c1", "42")).sink.tools.single().args.toString())
        val cancelled = run(client.round(exec("c2", "43")).sink.tools.single().args.toString())
        val poll = ClientScriptRequest()
        assertEquals(null, checkNotNull(client.scripts.step(waiting, poll)).done)
        assertEquals(null, checkNotNull(client.scripts.step(cancelled, poll)).done)
        client.scripts.step(cancelled, ClientScriptRequest(stop = true))
        engine.closed = true
        assertEquals("", checkNotNull(client.scripts.step(cancelled, poll)).done)
        val done = checkNotNull(client.scripts.step(waiting, poll))
        assertTrue(done.done.orEmpty().endsWith("admitted"), done.done)
        assertEquals(done, client.scripts.step(waiting, poll))
        assertEquals(2, engine.started)
    }

    private inner class Client(
        val engine: Engine,
        clock: Clock = MutableClock(1_000),
        media: ResponsesToolResultMedia = media(),
    ) {
        private val bridge = bridge(engine, clock = clock)
        val scripts = bridge.clientScripts
        private val builder = CodexCodeModeTurnBuilder(bridge, media, codeModeOnly = backendCodeModeOnly)

        fun prepare(
            scriptTool: Boolean = true,
            messages: String = "",
            history: List<JsonObject> = emptyList(),
        ): BuiltTurn {
            val names = listOf("Read") + listOf(CLIENT_SCRIPT_TOOL).filter { scriptTool }
            val tools = names.joinToString { """{"name":"$it","description":"$it","input_schema":{"type":"object"}}""" }
            val more = if (messages.isEmpty()) "" else ",$messages"
            val body = AnthropicParse.parseAnthropicBody(
                """{"model":"gpt-6-astra","max_tokens":128,"tools":[$tools],"messages":[{"role":"user",""" +
                    """"content":"start"}$more]}""",
            )
            val plain = built("gpt-6-astra", lite = true)
            val first = plain.requestBody.getValue("input").jsonArray
            val declared = JsonArray(names.map { buildJsonObject { put("type", "function"); put("name", it) } })
            val opening = JsonObject(first.first().jsonObject + ("tools" to declared))
            val input = JsonArray(listOf(opening) + first.drop(1) + history)
            val wire = plain.copy(requestBody = JsonObject(plain.requestBody + ("input" to input)))
            return builder.prepare(body, "session", wire)
        }

        suspend fun round(call: GatewayCustomCall, scriptTool: Boolean = true, messages: String = ""): Round {
            val sink = RecordingSink()
            val prepared = prepare(scriptTool, messages)
            val outcome = checkNotNull(prepared.roundInterceptor)
                .intercept(prepared.requestBody.toString(), sink) { RoundResult.Outcome(success(call)) }.turn()
            return Round(sink, outcome as TurnOutcome.Success)
        }

        suspend fun finish(call: GatewayCustomCall): String {
            val id = run(round(call).sink.tools.single().args.toString())
            return checkNotNull(scripts.step(id, ClientScriptRequest())?.done)
        }

        /** Runs [call]'s script to its end, and gives the tool call the client keeps for it. */
        suspend fun ran(call: GatewayCustomCall): SeenTool {
            val sent = round(call).sink.tools.single()
            checkNotNull(scripts.step(run(sent.args.toString()), ClientScriptRequest())?.done)
            return sent
        }

        /** Runs a script whose one call the client answers with [answer], and gives the call the client keeps. */
        suspend fun ranReading(answer: ClientScriptResult): SeenTool {
            val sent = round(exec("c1", "x")).sink.tools.single()
            val id = run(sent.args.toString())
            scripts.step(id, ClientScriptRequest())
            scripts.step(id, ClientScriptRequest(results = listOf(answer)))
            checkNotNull(scripts.step(id, ClientScriptRequest())?.done)
            return sent
        }

        /** What the control route asks for this conversation. */
        suspend fun interrupt(): CodeModeInterruptOutcome =
            bridge.interruptActiveCells("session", AgentConversationKey.of("", null))

        /** `splice restart`: the next daemon starts here, while this one finishes the answers it is giving. */
        fun handOver() {
            bridge.onHeadRetire()
            bridge.onProviderStop()
        }

        /** The daemon that handed over has given its last answer. */
        fun end() = bridge.onHeadStop()
    }

    private data class Round(val sink: RecordingSink, val outcome: TurnOutcome.Success)

    private fun run(input: String): String =
        JsonScalars.str(Json.parseToJsonElement(input).jsonObject, "run").orEmpty()

    private fun history(sent: SeenTool, output: String): List<JsonObject> = listOf(
        buildJsonObject {
            put(
                "type",
                "function_call",
            ); put("call_id", sent.id); put("name", CLIENT_SCRIPT_TOOL); put("arguments", sent.args.toString())
        },
        buildJsonObject { put("type", "function_call_output"); put("call_id", sent.id); put("output", output) },
    )

    private fun pdfAnswer() = ClientScriptResult(
        "n1",
        "PDF file read",
        media = listOf(
            Json.parseToJsonElement(
                """{"type":"document","source":{"type":"base64","media_type":"application/pdf","data":"$PDF"}}""",
            ).jsonObject,
        ),
    )

    private fun success(call: GatewayCustomCall) = TurnOutcome.Success(
        hasToolUse = false,
        incomplete = false,
        usage = Usage(),
        handoffs = RoundHandoffs(customCalls = listOf(call)),
    )

    private fun exec(id: String, source: String) = GatewayCustomCall(
        id,
        "exec",
        source,
        buildJsonObject {
            put("type", "custom_tool_call"); put("call_id", id); put("name", "exec"); put("input", source)
        },
    )

    private fun wait(id: String, arguments: String) = GatewayCustomCall(
        id,
        "wait",
        arguments,
        buildJsonObject {
            put("type", "function_call"); put("call_id", id); put("name", "wait"); put("arguments", arguments)
        },
    )

    /** One engine cell that plays [steps], and what reached it. */
    private class Engine(vararg steps: CodeModeStep) : NativeCodeModeLifecycle, NativeCodeModeCell {
        private val steps = ArrayDeque(steps.toList())
        private var options = NativeCodeModeOptions()
        val given = mutableListOf<CodeModeResult>()
        val windows = mutableListOf<Long>()
        var started = 0
        var closed = false

        /** The pool holds one script: a second starts once the first is closed. */
        var oneSlot = false

        /** What an observation still open when the script is terminated ends with. */
        var cutOff: CodeModeStep = CodeModeStep.Completed("", terminated = true)
        private val ending = CompletableDeferred<CodeModeStep>()
        val endedSessions = mutableListOf<String>()
        override val cellId = "stable"

        suspend fun notify(text: String) {
            options.notifications?.deliver(NativeCodeModeNotification("s", cellId, options.toolCallId.orEmpty(), text))
        }

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell = error("native lifecycle must be used")

        override suspend fun startNativeSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
            options: NativeCodeModeOptions,
        ): NativeCodeModeCell {
            val held = started > 0 && !closed
            if (oneSlot && held) throw CodeModeCapacityException("1 of 1 slots taken")
            this.options = options
            started++
            return this
        }

        override suspend fun advance(results: List<CodeModeResult>): CodeModeStep = observe(0)
        override suspend fun observe(yieldTimeMs: Long): CodeModeStep {
            windows += yieldTimeMs
            // The reader hears of a termination after the one who asked for it.
            return steps.removeFirstOrNull() ?: ending.await().also { yield() }
        }
        override suspend fun submitResults(results: List<CodeModeResult>) {
            given += results
        }
        override suspend fun terminate(): CodeModeStep {
            ending.complete(cutOff)
            return CodeModeStep.Completed("", terminated = true)
        }
        override fun closeSession(sessionKey: String) {
            endedSessions += sessionKey
        }
        override fun close() {
            closed = true
        }
    }
}

private const val CLIENT_COPY = "what the client kept"

private const val PDF = "JVBERi0xLjQK"

private const val ONE_PIXEL =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
