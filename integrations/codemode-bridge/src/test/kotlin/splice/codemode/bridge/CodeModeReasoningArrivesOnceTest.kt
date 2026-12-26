// NEW: the reasoning of a script's own round reaches the upstream body once, whichever path carried it.
// A round's reasoning can arrive by two paths: the ordinary builder puts the cached envelopes in the client's
// history before the call (ResponsesInputTools.appendToolUse), and the script's record stores the same
// envelopes as its continuity replay. The rewrite must emit each distinct item once at the script's slot.
package splice.codemode.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import splice.codemode.bridge.history.CodexCodeModeHistory
import splice.codemode.bridge.state.native.CodeModeAnchorCapture
import splice.core.reasoning.ReasoningReplay
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.util.LogSink
import splice.dialect.responses.request.AssistantPhase
import splice.dialect.responses.request.ResponsesAssistantText
import splice.dialect.responses.request.ResponsesContextMessage
import splice.upstream.codemode.CodeModeResult

internal class CodeModeReasoningArrivesOnceTest : CodeModeBridgeTestSupport() {
    private val codec = CodexCodeModeHistoryCodec(Json)
    private val history = listOf(
        element("""{"role":"developer","content":"s"}"""),
        element("""{"role":"user","content":"Fix it."}"""),
    )
    private val round = listOf(reasoning("rs-a"), reasoning("rs-b"), reasoning("rs-c"))

    @Test
    fun `a round's reasoning in the client's history and in the record is emitted once before the callback`() {
        val client = history + round + callback("call-0")

        assertEquals(round, reasoningIn(rewrite(client, record(history))))
    }

    @Test
    fun `a round's reasoning in the client's history and in the record is emitted once past a context message`() {
        val client = history + round + ResponsesContextMessage.item("synthetic context") + callback("call-0")

        assertEquals(round, reasoningIn(rewrite(client, record(history))))
    }

    @Test
    fun `a record with no copy in the client's history still emits its reasoning once`() {
        assertEquals(round, reasoningIn(rewrite(history + callback("call-0"), record(history))))
    }

    @ParameterizedTest
    @CsvSource("true,false", "false,false", "true,true", "false,true")
    fun `normalized and native reasoning with one id retain the native payload once at its verified slot`(
        nativeSource: Boolean,
        coalesced: Boolean,
    ) {
        val native = round.map { JsonObject((it.jsonObject - "summary") + ("status" to JsonPrimitive("completed"))) }
        val normalized = native.map {
            checkNotNull(ReasoningReplay.decodeReasoningEnvelope(ReasoningReplay.encodeReasoningEnvelope(it)))
        }
        val source = if (nativeSource) native else normalized
        val echoed = if (nativeSource) normalized else native
        val before = ResponsesAssistantText.item("before the middle reasoning", AssistantPhase.COMMENTARY)
        val after = ResponsesAssistantText.item("after the middle reasoning", AssistantPhase.COMMENTARY)
        val continuity = CodexCodeModeWire(Json, LogSink {}).continuity(
            TurnOutcome.Success(
                false,
                false,
                Usage(),
                handoffs = RoundHandoffs(nativePrefix = listOf(source[0], before, source[1], after, source[2])),
            ),
        )
        val owner = record(history).apply {
            update { copy(carry = carry.copy(continuity = continuity.logicalItems)) }
            update { copy(carry = carry.copy(replay = continuity.replayItems)) }
        }
        val clientEcho = if (coalesced) {
            val joined = ResponsesAssistantText.item(
                "before the middle reasoningafter the middle reasoning",
                AssistantPhase.COMMENTARY,
            )
            listOf(echoed[0], joined, echoed[1], echoed[2])
        } else {
            listOf(echoed[0], before, echoed[1], after, echoed[2])
        }
        val later = ResponsesAssistantText.item(
            "before the middle reasoningafter the middle reasoning",
            AssistantPhase.COMMENTARY,
        )
        val client = history + clientEcho + callback("call-0") + later
        val actual = rewrite(client, owner)
        val expected = history + listOf(native[0], before, native[1], after, native[2]) +
            listOf(CodeModeCallReplay.item(owner), codec.customOutput(owner), later)

        assertEquals(expected, actual, "same-id copies collapse without erasing distinct ids or native payload fields")
        assertEquals(actual, rewrite(actual, owner), "a second canonicalization preserves the exact native prefix")
    }

    private fun reasoningIn(items: List<JsonElement>): List<JsonElement> =
        items.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning" }

    private fun rewrite(input: List<JsonElement>, record: CodeModeRecord): List<JsonElement> {
        val result = CodexCodeModeHistory(Json).canonicalize(body(input), listOf(record))
        assertEquals(emptyList<String>(), result.omitted.map { it.reason }, "the record places")
        return checkNotNull(codec.root(checkNotNull(result.bodyJson))).second
    }

    private fun record(baseline: List<JsonElement>): CodeModeRecord {
        val boundary = checkNotNull(CodeModeAnchorCapture.inputBoundary(body(baseline), emptyList(), codec))
        return CodeModeRecordState(
            id = "script-0",
            key = "key",
            phase = CodeModePhase.COMPLETED,
            origin = CodeModeOrigin(
                outer = outer("script-0").raw,
                outerCallId = "script-0",
                source = "source",
                baseline = CodeModeBaseline(
                    inputCount = boundary.fullCount,
                    inputDigest = "",
                    logicalCount = boundary.logicalCount,
                    logicalDigest = "",
                    metadataVersion = CODE_MODE_METADATA_VERSION,
                ),
            ),
            progress = CodeModeProgress(output = "done", updatedAt = 1_000, lastDigest = "request"),
            carry = CodeModeNativeContinuity(
                segments = boundary.nativeSegments,
                continuity = emptyList(),
                replay = listOf(CodeModeNativeSegment(0, round)),
            ),
        ).live().also { record ->
            record.update { copy(replayAnchors = boundary.replayAnchors) }
            record.update {
                copy(accepted = accepted.accepting(mapOf("call-0" to CodeModeResult("call-0", "result")), emptyMap()))
            }
            record.update {
                val nextIssued = CodeModeIssuedStep(
                    "request",
                    listOf(CodeModePending("runtime", "call-0", "Read", JsonObject(emptyMap()), true)),
                )
                copy(issued = issued + nextIssued)
            }
        }
    }

    private fun callback(id: String): List<JsonElement> = listOf(
        element("""{"type":"function_call","call_id":"$id","name":"Read","arguments":"{}"}"""),
        element("""{"type":"function_call_output","call_id":"$id","output":"result"}"""),
    )

    private fun reasoning(id: String) =
        element("""{"type":"reasoning","id":"$id","summary":[],"encrypted_content":"e"}""")

    private fun body(items: List<JsonElement>): String = JsonObject(mapOf("input" to JsonArray(items))).toString()
    private fun element(text: String): JsonElement = Json.parseToJsonElement(text)
}
