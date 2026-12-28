package splice.codemode.bridge

import com.sun.management.ThreadMXBean
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.codemode.bridge.history.CodexCodeModeHistory
import splice.codemode.bridge.state.CodeModeHistoryAnchor
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.Tear
import splice.core.perf.InputDigest
import splice.core.turn.TurnOutcome
import splice.upstream.ReanchorRound
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeStep
import java.lang.management.ManagementFactory

class CodexCodeModeHistoryTest : CodeModeBridgeTestSupport() {
    /** Older journals did not capture following witnesses. A recovery's private partial must not make their stale
     *  placement metadata replace the authoritative request that GPT was already sent. */
    @ParameterizedTest
    @ValueSource(strings = ["anchor", "unexpected-offset"])
    fun `recovery keeps GPT's script when an older record has stale placement metadata`(reason: String) = runTest {
        val runtime = ScriptedRuntime(
            ArrayDeque(listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done"))),
        )
        val manager = bridge(runtime)
        try {
            val history = completedRecoveryHistory(manager)
            val (client, record, request) = history
            val partial = Json.parseToJsonElement(
                """{"type":"reasoning","id":"synthetic-recovery","encrypted_content":"synthetic partial"}""",
            ).jsonObject
            val failure = TurnOutcome.Failure(
                cause = FailureCause.Path.Torn(Tear.NO_TERMINAL, toolOpen = false),
                at = Position(Moment.MID_CONTENT, streamBegan = true),
                evidence = FailureEvidence("synthetic dropped stream"),
                partial = TurnOutcome.PartialRound(nativePrefix = listOf(partial)),
            )
            val interceptor = manager.interceptor(turn(history.callbackId, "A"), disableParallel = false)
            var previous = JsonObject(emptyMap())
            interceptor.intercept(client.toString(), RecordingSink()) { posted ->
                previous = Json.parseToJsonElement(posted).jsonObject
                RoundResult.Outcome(failure)
            }
            staleRecoveryPlacement(record, reason, request)
            val marker = Json.parseToJsonElement("""{"role":"user","content":"synthetic recovery marker"}""")
            val recovered = JsonObject(
                client + ("input" to JsonArray(client.getValue("input").jsonArray + partial + marker)),
            )
            val legacy = CodexCodeModeHistory(Json).canonicalize(codeModeBody(recovered.toString()), listOf(record))
            assertTrue(legacy.omitted.any { reason in it.reason }, "the fixture reproduces $reason: ${legacy.omitted}")
            interceptor.reanchor(ReanchorRound(client, failure, 1))
            var sent = JsonObject(emptyMap())
            val result = interceptor.intercept(recovered.toString(), RecordingSink()) { posted ->
                sent = Json.parseToJsonElement(posted).jsonObject
                RoundResult.Outcome(completedOutcome())
            }.turn()

            assertTrue(result is TurnOutcome.Success)
            assertEquals(
                previous.getValue("input").jsonArray + partial + marker,
                sent.getValue("input").jsonArray.toList(),
                "the recovered request keeps GPT's actual past and appends only the torn round and marker",
            )
            assertFalse(
                sent.getValue("input").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("function_call") },
            )
        } finally {
            manager.onHeadStop()
        }
    }

    private data class RecoveryHistory(
        val client: JsonObject,
        val record: CodeModeRecord,
        val request: JsonElement,
        val callbackId: String,
    )

    private suspend fun completedRecoveryHistory(manager: CodexCodeModeBridge): RecoveryHistory {
        val historical = Json.parseToJsonElement(
            """{"type":"reasoning","id":"synthetic-history","encrypted_content":"synthetic prior"}""",
        )
        val request = Json.parseToJsonElement("""{"role":"user","content":"synthetic existing request"}""")
        val baseline = Json.parseToJsonElement(BASE_REQUEST).jsonObject
        val initial = JsonObject(
            baseline + ("input" to JsonArray(baseline.getValue("input").jsonArray + historical + request)),
        )
        val first = RecordingSink()
        manager.interceptor(turn(), outer(), disableParallel = false)
            .intercept(initial.toString(), first) { RoundResult.Outcome(outerOutcome()) }
        val id = first.tools.single().id
        val plain = Json.parseToJsonElement(requestWithResult(id, "A")).jsonObject
        val items = plain.getValue("input").jsonArray
        val client = JsonObject(
            plain + ("input" to JsonArray(items.take(1) + historical + request + items.drop(1))),
        )
        manager.interceptor(turn(id, "A"), disableParallel = false)
            .intercept(client.toString(), RecordingSink()) { RoundResult.Outcome(completedOutcome()) }
        val record = manager.registry.recordsFor(
            stateFiles.records().single().getValue("key").jsonPrimitive.content,
        ).single()
        return RecoveryHistory(client, record, request, id)
    }

    private fun staleRecoveryPlacement(record: CodeModeRecord, reason: String, request: JsonElement) {
        val anchors = checkNotNull(record.replayAnchors)
        record.update {
            val nextReplayAnchors = if (reason == "anchor") {
                anchors.copy(
                    baseline = CodeModeHistoryAnchor("synthetic-missing-anchor", 0),
                    nativeFollowing = emptyMap(),
                )
            } else {
                anchors.copy(
                    native = anchors.native.mapValues { CodeModeHistoryAnchor(InputDigest.hex(request), 0) },
                    nativeFollowing = emptyMap(),
                )
            }
            copy(replayAnchors = nextReplayAnchors)
        }
    }

    @Test
    fun `persisted input digest is byte stable across digest owner relocation`() {
        val codec = CodexCodeModeHistoryCodec(Json)
        val body = """{"input":[{"role":"developer","content":"preamble"},{"role":"user","content":"á"}]}"""
        val baseline = requireNotNull(codec.inputBoundary(body))
        assertEquals("1e5c5942b0178c373b12ed3d8fe82bae865430c7a8f0f98214b12fb997901608", baseline.fullDigest)
    }

    @Test
    fun `a native search ahead of a running script falls back once and the script still gets its result`() = runTest {
        val runtime = ScriptedRuntime(
            ArrayDeque(
                listOf(
                    CodeModeStep.Calls(listOf(call("runtime-read", "Read"))),
                    CodeModeStep.Completed("done"),
                ),
            ),
        )
        val manager = bridge(runtime)
        val readSink = RecordingSink()
        manager.interceptor(turn(), null, disableParallel = false)
            .intercept(baselineWithNativeSearch(), readSink) { RoundResult.Outcome(outerOutcome()) }
        val readId = readSink.tools.single().id
        var upstreamCalls = 0
        var posted = ""

        val outcome = manager.interceptor(turn(readId, "A"), null, disableParallel = false)
            .intercept(callbackWithUnexpectedSearch(readId), RecordingSink()) { body ->
                upstreamCalls++
                posted = body
                RoundResult.Outcome(completedOutcome())
            }.turn()

        // The edited history is the client's, folded once: the script gets its result and finishes, and its exec
        // call and output go upstream in place of its client call. Until 2026-10-23 the script was abandoned here.
        assertTrue(outcome is TurnOutcome.Success)
        assertEquals(1, upstreamCalls)
        assertEquals(2, runtime.cell.advances, "the script got its result")
        assertFalse(readId in posted, "the script's call went upstream as a client call: $posted")
        assertEquals(2, Regex("outer-call").findAll(posted).count(), "the exec call and its output: $posted")
        assertTrue(logLines.none { "abandoned record" in it }, logLines.joinToString("\n"))
    }

    private fun baselineWithNativeSearch(): String =
        """
        {"input":[
          {"role":"developer","content":"s"},
          {"role":"user","content":"start"},
          {"type":"tool_search_call","call_id":"known-search","arguments":{"query":"release"}},
          {"type":"tool_search_output","call_id":"known-search","tools":[
            {"type":"function","name":"mcp__release__lookup"}
          ]}
        ]}
        """.trimIndent()

    private fun callbackWithUnexpectedSearch(readId: String): String =
        """
        {"input":[
          {"role":"developer","content":"s"},
          {"type":"tool_search_call","call_id":"unexpected-search","arguments":{"query":"edit"}},
          {"type":"tool_search_output","call_id":"unexpected-search","tools":[
            {"type":"function","name":"Edit"}
          ]},
          {"role":"user","content":"start"},
          {"type":"function_call","call_id":"$readId","name":"Read","arguments":"{}"},
          {"type":"function_call_output","call_id":"$readId","output":"A"}
        ]}
        """.trimIndent()
}

/** Byte parity and allocation ceilings are separate from worker and persistence behavior. */
class CodeModeHistoryAllocationTest {
    @Test
    fun `unchanged canonical history has no prompt sized serialization allocation`() {
        val input = """{"input":[{"role":"user","content":"${"x".repeat(1_000_000)}"}],"temperature":1e2}"""
        val history = CodexCodeModeHistory(Json)
        val allocated = allocated { history.canonicalize(input, emptyList()) }
        assertTrue(allocated < 4_000_000, "unchanged million-byte history allocated $allocated bytes")
        assertEquals(input, history.canonicalize(input, emptyList()).bodyJson)
    }

    @Test
    fun `borrowed wire items retain member order numeric lexemes and string escaping`() {
        val root = Json.parseToJsonElement(
            """{"input":[{"role":"user","content":"café 🧪\\n\\t\\\"\\\\",""" +
                """"literal":1e2,"negative":-0}],"ratio":1.00}""",
        ).jsonObject
        val codec = CodexCodeModeHistoryCodec(Json)
        val input = root.getValue("input").jsonArray
        val conversation = codec.conversation(codec.projection.project(input))
        val rebuilt = checkNotNull(codec.rebuilt(root, conversation, conversation.body).bodyJson)
        assertEquals(root.toString(), rebuilt)
        val malformed = JsonObject(
            mapOf("input" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("\uD800")))),
        )
        val projected = codec.conversation(codec.projection.project(malformed.getValue("input").jsonArray))
        val output = codec.rebuilt(malformed, projected, projected.body).bodyJson
        assertEquals(malformed.toString(), output)
    }

    private fun allocated(action: () -> Unit): Long {
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        assertTrue(bean.isThreadAllocatedMemorySupported)
        bean.isThreadAllocatedMemoryEnabled = true
        repeat(8) { action() }
        val thread = Thread.currentThread().threadId()
        val start = bean.getThreadAllocatedBytes(thread)
        repeat(8) { action() }
        return (bean.getThreadAllocatedBytes(thread) - start) / 8
    }
}
