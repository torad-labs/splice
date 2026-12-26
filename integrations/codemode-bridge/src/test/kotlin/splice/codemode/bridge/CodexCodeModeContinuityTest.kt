package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.stream.CodeModeSourceState
import splice.core.parse.AnthropicParse
import splice.core.reasoning.ReasoningReplay
import splice.core.turn.ReasoningDisplay
import splice.core.turn.RoundHandoffs
import splice.core.turn.RoundText
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.dialect.responses.buildResponsesTestRequest
import splice.provider.codex.CodexQuirks
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeStep

class CodexCodeModeContinuityTest : CodeModeBridgeTestSupport() {
    @Test
    fun `builder assistant text is expected continuity during dependent resume`() = runTest {
        val runtime = ScriptedRuntime(
            ArrayDeque(
                listOf(
                    CodeModeStep.Calls(listOf(call("runtime-read", "Read"))),
                    CodeModeStep.Calls(listOf(call("runtime-edit", "Edit"))),
                ),
            ),
        )
        val manager = bridge(runtime)
        val readSink = RecordingSink()
        val started = manager.interceptor(turn(), null, disableParallel = false)
            .intercept(responsesBody(INITIAL_MESSAGES), readSink) {
                RoundResult.Outcome(textOuterOutcome("outer-a"))
            }.turn()
        assertTrue((started as TurnOutcome.Success).hasToolUse)

        val readId = readSink.tools.single().id
        val editSink = RecordingSink()
        val resumed = manager.interceptor(turn(readId, "A"), null, disableParallel = false)
            .intercept(
                responsesBody(callbackMessages(readId, includeReasoning = false)),
                editSink,
            ) { error("upstream must not run") }.turn()

        assertTrue((resumed as TurnOutcome.Success).hasToolUse)
        assertEquals(listOf("Edit"), editSink.tools.map { it.name })
        assertEquals(2, runtime.cell.advances)
    }

    @Test
    fun `builder reasoning and text remain single and ordered through completed A then B`() = runTest {
        val runtime = QueuedRuntime(
            ArrayDeque(
                listOf(
                    ArrayDeque(listOf(CodeModeStep.Completed("one"))),
                    ArrayDeque(
                        listOf(
                            CodeModeStep.Calls(listOf(call("runtime-read", "Read"))),
                            CodeModeStep.Completed("two"),
                        ),
                    ),
                ),
            ),
        )
        val manager = bridge(runtime)
        val readSink = RecordingSink()
        var posts = 0
        val started = manager.interceptor(turn(), null, disableParallel = false)
            .intercept(responsesBody(INITIAL_MESSAGES), readSink) {
                posts++
                RoundResult.Outcome(if (posts == 1) continuityOuterOutcome("outer-a") else outerOutcome("outer-b"))
            }.turn()
        assertTrue((started as TurnOutcome.Success).hasToolUse)
        assertEquals(2, posts)

        val readId = readSink.tools.single().id
        var finalPost = ""
        val resumed = manager.interceptor(turn(readId, "A"), null, disableParallel = false)
            .intercept(
                responsesBody(callbackMessages(readId, includeReasoning = true), replayReasoning = true),
                RecordingSink(),
            ) { body ->
                finalPost = body
                RoundResult.Outcome(completedOutcome())
            }.turn()

        assertTrue(resumed is TurnOutcome.Success)
        assertContinuityOrder(finalPost)
    }

    @Test
    fun `an unfinished call replays its admitted prefix without replacing retained raw state`() {
        val record = CodeModeRecords.of("synthetic-partial", 1)
        val raw = JsonObject(record.origin.outer + ("input" to JsonPrimitive("")))
        val prefix = "await tools.Read({fixture:'synthetic'});\nawait "
        record.update { copy(origin = origin.copy(outer = raw)) }
        record.update { copy(origin = origin.copy(source = prefix)) }
        val replayed = CodeModeCallReplay.item(record)
        assertEquals(prefix, replayed.getValue("input").jsonPrimitive.content)
        assertEquals(raw - "input", replayed - "input", "all other model-authored fields stay exact")
        assertSame(raw, record.origin.outer, "rendering must not retain another raw source payload")
        assertSame(prefix, record.origin.source)
    }

    @Test
    fun `a certified terminal call is replayed as the original model item`() {
        val record = CodeModeRecords.of("synthetic-terminal", 1)
        record.update {
            val next = JsonObject(record.origin.outer + ("provider_field" to JsonPrimitive("synthetic-terminal-value")))
            copy(origin = origin.copy(outer = next))
        }
        record.update { copy(sourceState = CodeModeSourceState(complete = true)) }
        val replayed = CodeModeCallReplay.item(record)
        assertSame(record.origin.outer, replayed, "terminal model bytes and fields remain authoritative")
    }

    private fun responsesBody(messages: String, replayReasoning: Boolean = false): String {
        val raw = """
            {
              "model":"gpt-6-astra",
              "tools":[
                {"name":"Read","input_schema":{"type":"object"}},
                {"name":"Edit","input_schema":{"type":"object"}}
              ],
              "messages":[$messages]
            }
        """.trimIndent()
        val parsed = AnthropicParse.parseAnthropicBody(raw)
        // Codex's own quirks: code mode runs on lite requests only, whose assistant text carries its
        // phase (V4-335).
        return buildResponsesTestRequest(
            CodexQuirks().defaultQuirks(),
            parsed,
            model = "gpt-6-astra",
            showReasoning = ReasoningDisplay.TEXT,
            replayReasoning = replayReasoning,
        ).toString()
    }

    private fun callbackMessages(toolId: String, includeReasoning: Boolean): String {
        val reasoning = if (includeReasoning) {
            """{"type":"redacted_thinking","data":"${reasoningEnvelope()}"},"""
        } else {
            ""
        }
        return """
            {"role":"user","content":"start"},
            {"role":"assistant","content":[
              $reasoning
              {"type":"text","text":"$PREFACE"},
              {"type":"tool_use","id":"$toolId","name":"Read","input":{}}
            ]},
            {"role":"user","content":[
              {"type":"tool_result","tool_use_id":"$toolId","content":"A"}
            ]}
        """.trimIndent()
    }

    private fun textOuterOutcome(callId: String) = TurnOutcome.Success(
        false,
        false,
        Usage(inputTokens = 100),
        text = RoundText(bodyText = PREFACE, emittedText = true),
        handoffs = RoundHandoffs(customCalls = listOf(outer(callId))),
    )

    private fun continuityOuterOutcome(callId: String) = textOuterOutcome(callId).run {
        copy(handoffs = handoffs.copy(reasoningEnvelopes = listOf(reasoningEnvelope())))
    }

    private fun reasoningEnvelope(): String = checkNotNull(
        ReasoningReplay.encodeReasoningEnvelope(
            buildJsonObject {
                put("type", "reasoning")
                put("id", REASONING_ID)
                put("encrypted_content", "encrypted")
            },
        ),
    )

    private fun assertContinuityOrder(bodyJson: String) {
        val input = Json.parseToJsonElement(bodyJson).jsonObject.getValue("input").jsonArray
        val reasoning = input.filter { item ->
            item.jsonObject["id"]?.jsonPrimitive?.content == REASONING_ID
        }
        val assistant = input.filter { item ->
            item.jsonObject["content"]?.jsonPrimitive?.content == PREFACE
        }
        assertEquals(1, reasoning.size)
        assertEquals(1, assistant.size)
        val reasoningIndex = input.indexOf(reasoning.single())
        val assistantIndex = input.indexOf(assistant.single())
        val outerAIndex = input.indexOfFirst { "outer-a" in it.toString() }
        val outerBIndex = input.indexOfFirst { "outer-b" in it.toString() }
        assertTrue(reasoningIndex < assistantIndex)
        assertTrue(assistantIndex < outerAIndex)
        assertTrue(outerAIndex < outerBIndex)
    }

    private companion object {
        const val INITIAL_MESSAGES = """{"role":"user","content":"start"}"""
        const val PREFACE = "working through the request"
        const val REASONING_ID = "reasoning-a"
    }
}
