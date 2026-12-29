package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.AbsorbedRounds
import splice.core.turn.ResponseShape
import splice.core.turn.RoundHandoffs
import splice.core.turn.RoundText
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.turn.UsageHistory
import splice.core.turn.UsageOrigin
import splice.core.util.JsonScalars
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeStep

class CodexCodeModeBridgeTest : CodeModeBridgeTestSupport() {
    // V4-107: HeadServer.restart is onHeadStop then start on the SAME provider, and a runtime's close()
    // is terminal. Reusing the closed runtime failed every code-mode turn until the daemon restarted.
    @Test
    fun `a head restart opens a fresh runtime, so code mode survives stop then start`() = runTest {
        val opened = mutableListOf<TerminalRuntime>()
        val bridge = restartableBridge(opened)
        assertTrue(runScript(bridge, "outer-1") is TurnOutcome.Success)

        bridge.onHeadStop()
        val after = runScript(bridge, "outer-2")

        assertTrue(after is TurnOutcome.Success, "the first turn after a restart must run: $after")
        assertEquals(2, opened.size, "the restarted head opened its own runtime")
        assertTrue(opened.first().closed && !opened.last().closed)
    }

    /** Mirrors JvmCodeModeRuntime: close() is terminal, and a start after it fails. */
    private class TerminalRuntime : CodeModeRuntime {
        var closed = false

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell {
            check(!closed) { "Code-mode runtime is closed" }
            return ScriptedCell(ArrayDeque(listOf(CodeModeStep.Completed("done"))))
        }

        override fun close() {
            closed = true
        }
    }

    private fun restartableBridge(opened: MutableList<TerminalRuntime>) = CodexCodeModeBridge(
        CodeModeBridgeConfig({ TerminalRuntime().also(opened::add) }, stateLocation()),
    )

    private suspend fun runScript(bridge: CodexCodeModeBridge, callId: String): TurnOutcome {
        var posts = 0
        return bridge.interceptor(turn(), null, disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
            RoundResult.Outcome(if (++posts == 1) outerOutcome(callId) else completedOutcome())
        }.turn()
    }

    @Test
    fun `immediate completion rewrites opaque pair and aggregates real upstream usage`() = runTest {
        val bridge = bridge(ScriptedRuntime(ArrayDeque(listOf(CodeModeStep.Completed("answer")))))
        var upstreamCalls = 0
        var rewritten = ""
        val outcome = bridge.interceptor(turn(), null, disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { body ->
                upstreamCalls++
                val scriptCall = RoundHandoffs(customCalls = listOf(outer()))
                RoundResult.Outcome(
                    if (upstreamCalls == 1) {
                        TurnOutcome.Success(false, false, Usage(10, 2, 3, 1), handoffs = scriptCall)
                    } else {
                        rewritten = body
                        TurnOutcome.Success(
                            false,
                            false,
                            Usage(20, 4, 5, 2),
                            text = RoundText(bodyText = "final"),
                            shape = ResponseShape(messageClosed = true),
                        )
                    },
                )
            }.turn() as TurnOutcome.Success

        assertEquals(2, upstreamCalls)
        assertExecPair(rewritten, "answer")
        assertEquals("final", outcome.text.bodyText)
        // The script round was a request of its own: its input is absorbed beside the final round's.
        val script = AbsorbedRounds(rounds = 1, inputTokens = 10, cachedTokens = 3, outputTokens = 2)
        assertEquals(Usage(20, 6, 5, 3, origin = UsageOrigin(history = UsageHistory(absorbed = script))), outcome.usage)
    }

    @Test
    fun `consecutive completed scripts continue through one upstream loop`() = runTest {
        val runtime = QueuedRuntime(
            ArrayDeque(
                listOf(
                    ArrayDeque(listOf(CodeModeStep.Completed("one"))),
                    ArrayDeque(listOf(CodeModeStep.Completed("two"))),
                ),
            ),
        )
        val bridge = bridge(runtime)
        var calls = 0
        var finalBody = ""
        val outcome = bridge.interceptor(turn(), null, disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { body ->
                calls++
                RoundResult.Outcome(
                    when (calls) {
                        1 -> TurnOutcome.Success(
                            false,
                            false,
                            Usage(1, 1),
                            handoffs = RoundHandoffs(customCalls = listOf(outer("outer-1", "first"))),
                        )
                        2 -> TurnOutcome.Success(
                            false,
                            false,
                            Usage(2, 1),
                            handoffs = RoundHandoffs(customCalls = listOf(outer("outer-2", "second"))),
                        )
                        else -> {
                            finalBody = body
                            completedOutcome()
                        }
                    },
                )
            }.turn()

        assertTrue(outcome is TurnOutcome.Success)
        assertEquals(3, calls)
        assertEquals(listOf("first", "second"), runtime.sources)
        assertTrue("outer-1" in finalBody && "outer-2" in finalBody)
        assertTrue("one" in finalBody && "two" in finalBody)
    }

    @Test
    fun `dependent calls cross client requests without an intervening upstream call`() = runTest {
        val steps = listOf(
            CodeModeStep.Calls(listOf(call("runtime-1", "Read", "path" to "a"))),
            CodeModeStep.Calls(listOf(call("runtime-2", "Edit", "file" to "b"))),
            CodeModeStep.Completed("done"),
        )
        val runtime = ScriptedRuntime(ArrayDeque(steps))
        val bridge = bridge(runtime)
        val sink1 = RecordingSink()
        val first = bridge.interceptor(turn(), outer(), disableParallel = false)
        var upstreamCalls = 0
        val firstOutcome = first.intercept(BASE_REQUEST, sink1) {
            upstreamCalls++
            val call = RoundHandoffs(customCalls = listOf(outer()))
            RoundResult.Outcome(TurnOutcome.Success(false, false, Usage(inputTokens = 100), handoffs = call))
        }.turn()
        assertTrue((firstOutcome as TurnOutcome.Success).hasToolUse)
        assertEquals(100, firstOutcome.usage.inputTokens)
        assertEquals(listOf("Read"), sink1.tools.map { it.name })
        assertEquals(1, upstreamCalls)
        val readId = sink1.tools.single().id
        val sink2 = RecordingSink()
        val second = bridge.interceptor(turn(resultId = readId, result = "A"), null, disableParallel = false)
        val secondOutcome = second.intercept(requestWithResult(readId, "A"), sink2) {
            upstreamCalls++
            RoundResult.Outcome(completedOutcome())
        }.turn()
        assertTrue((secondOutcome as TurnOutcome.Success).hasToolUse)
        assertEquals(listOf("Edit"), sink2.tools.map { it.name })
        assertEquals(1, upstreamCalls, "resuming the cell must not call the model")
        val editId = sink2.tools.single().id
        val sink3 = RecordingSink()
        val third = bridge.interceptor(turn(resultId = editId, result = "B"), null, disableParallel = false)
        val thirdOutcome = third.intercept(requestWithTwoResults(readId, editId), sink3) { rewritten ->
            upstreamCalls++
            assertExecPair(rewritten, "done")
            assertFalse(readId in rewritten)
            assertFalse(editId in rewritten)
            RoundResult.Outcome(completedOutcome())
        }.turn()
        assertFalse((thirdOutcome as TurnOutcome.Success).hasToolUse)
        assertEquals(true to false, secondOutcome.usage.origin.localStep to thirdOutcome.usage.origin.localStep)
        assertEquals(2, upstreamCalls)
        assertEquals(listOf("runtime-1", "runtime-2"), runtime.cell.results.flatten().map { it.id })
    }

    /** [body] carries the script's exec call followed by its one output, both under the outer call's id. */
    private fun assertExecPair(body: String, output: String) {
        val script = Json.parseToJsonElement(body).jsonObject.getValue("input").jsonArray.map { it.jsonObject }
            .filter { JsonScalars.str(it, "type").orEmpty().startsWith("custom_tool_call") }
        assertEquals(
            listOf("custom_tool_call" to "outer-call", "custom_tool_call_output" to "outer-call"),
            script.map { JsonScalars.str(it, "type") to JsonScalars.str(it, "call_id") },
        )
        assertTrue(output in JsonScalars.str(script.last(), "output").orEmpty(), body)
    }

    @Test
    fun `turn builder arms canonical lite requests, compactions included`() {
        val manager = bridge(ScriptedRuntime(ArrayDeque(listOf(CodeModeStep.Completed("ok")))))
        val builder = CodexCodeModeTurnBuilder(manager, media(), codeModeOnly = backendCodeModeOnly)
        // 2026-09-21: a compaction is built exactly like a turn — same splice_exec declaration, same guidance, same
        // interceptor — so its upstream bytes share the turn's cached prefix. 2026-10-09: the preparation no longer
        // takes the provider's compaction flag, so that equivalence is structural and no call can diverge on it.
        listOf("gpt-6-astra", "gpt-6-sol", "gpt-6-astra[1m]", "GPT-6-SOL[500K]").forEach { model ->
            val prepared = builder.prepare(toolBody(), "s", built(model, lite = true))
            assertTrue(prepared.roundInterceptor != null, model)
        }
        listOf("not-gpt-6-astra", "gpt-6-astra-preview", "gpt-6-astra[preview]").forEach { model ->
            val prepared = builder.prepare(toolBody(), "s", built(model, lite = true))
            assertTrue(prepared.roundInterceptor == null, model)
        }
        val toolless = builder.prepare(toollessBody(), "s", built("gpt-6-astra", lite = true))
        val nonLite = builder.prepare(toolBody(), "s", built("gpt-6-astra", lite = false))
        val named = builder.prepare(namedChoiceBody(), "s", built("gpt-6-astra", lite = true))
        assertTrue(toolless.roundInterceptor == null)
        assertTrue(nonLite.roundInterceptor == null)
        assertTrue(named.roundInterceptor == null)
    }

    @Test
    fun `turn builder admits an image result as an announced marker, never a refusal`() {
        // V4-178: this was `assertThrows(IllegalArgumentException)` — the refusal that wedged a
        // live session on a screenshot (the image stays in history, so it refused every turn).
        // V4-179: the marker tells the truth about where the pixels went — a readable image is
        // DELIVERED beside the script's output; an unreadable one is omitted with the renderer's reason.
        val runtime = ScriptedRuntime(ArrayDeque(listOf(CodeModeStep.Completed("ok"))))
        val builder = CodexCodeModeTurnBuilder(bridge(runtime), media(), codeModeOnly = backendCodeModeOnly)
        val delivered = builder.toolResults(nonTextResultBody()).single().output
        assertEquals(
            "[image from tool_result toolu_splice_test: image/png, ${DARK_PNG.length} base64 chars",
            delivered.substringBefore(", delivered"),
        )
        assertTrue(delivered.contains("delivered to the model beside this script's output"), delivered)
        assertTrue(delivered.contains("text only"), delivered)
        // The whole turn still prepares: the interceptor is armed, nothing throws.
        val prepared = builder.prepare(nonTextResultBody(), "s", built("gpt-6-astra", lite = true))
        assertNotNull(prepared.roundInterceptor)

        val omitted = builder.toolResults(unreadableResultBody()).single().output
        assertEquals(
            "[image omitted by splice code-mode from tool_result toolu_splice_test: image/png, 0 base64 chars",
            omitted.substringBefore(" ("),
        )
        assertTrue(omitted.contains("original file"), omitted)

        // Text FOLLOWED by an image keeps the text AND announces the image, in order — the silent
        // `filterIsInstance` V4-114 refused to ship is still refused; the announcement is the point.
        val mixed = builder.toolResults(mixedResultBody()).single().output
        assertTrue(mixed.startsWith("ok[image from tool_result toolu_splice_test"), mixed)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `turn builder names a PDF a provider takes no files for as left out`() {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(CodeModeStep.Completed("ok"))))
        val builder = CodexCodeModeTurnBuilder(bridge(runtime), mediaWithoutFiles(), codeModeOnly = backendCodeModeOnly)
        val read = builder.toolResults(documentResultBody()).single().output
        assertTrue(read.startsWith("[document omitted by splice code-mode from tool_result toolu_splice_test"), read)
        assertTrue("input_file unsupported by this backend" in read, read)
        val follow = builder.toolMedia(documentResultBody()).getValue("toolu_splice_test").toString()
        assertTrue("input_file unsupported by this backend" in follow, follow)
        assertFalse("file_data" in follow, follow)
    }

    @Test
    fun `unknown current tool is refused before runtime receives results`() = runTest {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(CodeModeStep.Calls(listOf(call("r1", "Gone"))))))
        val outcome = bridge(runtime).interceptor(turn(), outer(), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome()) }.turn()
        assertTrue(outcome is TurnOutcome.Failure)
        assertTrue((outcome as TurnOutcome.Failure).evidence.message.contains("not in the current tool catalog"))
        assertEquals(1, runtime.cell.advances)
    }
}
