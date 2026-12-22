// NEW: sequential_cutoff rendering, ported from codex-rs (2026-08-26; session/turn.rs
// ReasoningSummaryDelta/PartAdded/SummaryDone arms + tests/suite/items.rs
// sequential_cutoff_renders_done_summaries_for_active_reasoning_item). In this mode the backend
// streams MULTIPLE reasoning items concurrently and each item's summary restates the running
// summary; summary DELTAS are noise, and the render surface is reasoning_summary_text.done of
// the ACTIVE item, with splice's conversation-scoped exact-match dedup as the second layer.
package splice.dialect.responses.stream

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.index.WireBlockIndex
import splice.core.turn.SharedSummaryParts
import splice.core.turn.TurnOutcome
import splice.dialect.responses.StreamTurnContext
import splice.dialect.responses.SummaryHandling
import splice.dialect.responses.WatchdogCaps
import splice.dialect.responses.reasoning.EmitEncryptedReasoning
import splice.dialect.responses.reasoning.ResponsesReanchorPolicy
import splice.upstream.ReanchorRound
import splice.upstream.TurnSignals
import splice.upstream.sse.WireSink

private class CutoffSink : WireSink {
    val out = mutableListOf<String>()
    private var next = 0
    override suspend fun openText(): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun openThinking(): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun openTool(id: String, name: String): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun textDelta(index: WireBlockIndex, text: String) = Unit
    override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) {
        out.add(thinking)
    }

    override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) = Unit
    override suspend fun closeBlock(index: WireBlockIndex) = Unit
    override suspend fun closeAll() = Unit
    override suspend fun addTextBlock(text: String) = Unit
    override suspend fun addRedactedThinking(data: String) = Unit
}

private fun cutoffCtx(shared: SharedSummaryParts = SharedSummaryParts()) = StreamTurnContext(
    compact = false,
    emitEncryptedReasoning = EmitEncryptedReasoning(false),
    encodeReasoningEnvelope = { "" },
    signals = TurnSignals(
        clientGone = { false },
        watchdogFired = { null },
    ),
    caps = WatchdogCaps(
        streamIdleMs = 180_000,
        upstreamTimeoutMs = 900_000,
    ),
    summary = SummaryHandling(
        dedupeRepeatedParts = true,
        partsShared = shared,
    ),
)

private fun ev(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

private val completed = ev(
    """{"type":"response.completed","response":{"id":"r1","usage":{"input_tokens":1,"output_tokens":1}}}""",
)

private fun added(id: String, oi: Int, type: String = "reasoning"): JsonObject =
    ev("""{"type":"response.output_item.added","output_index":$oi,"item":{"type":"$type","id":"$id"}}""")

private fun itemDone(id: String, oi: Int): JsonObject =
    ev("""{"type":"response.output_item.done","output_index":$oi,"item":{"type":"reasoning","id":"$id"}}""")

private fun summaryDone(id: String, oi: Int, si: Int, text: String): JsonObject =
    ev(
        """{"type":"response.reasoning_summary_text.done","item_id":"$id","output_index":$oi,""" +
            """"summary_index":$si,"text":"$text"}""",
    )

private fun delta(id: String, oi: Int, text: String): JsonObject =
    ev(
        """{"type":"response.reasoning_summary_text.delta","item_id":"$id","output_index":$oi,""" +
            """"delta":"$text"}""",
    )

class SequentialCutoffRenderTest {

    @Test
    fun `a confirmed status finishes before the next part without losing the rest of its item`() = runTest {
        for (context in listOf(ctx(), cutoffCtx())) {
            val sink = RecordingSink()
            val status = "**Checking files**"
            val next = "Only the stylesheet needs a change."
            val upstream = flow {
                emit(added("rs_status", 0))
                emit(delta("rs_status", 0, status))
                assertTrue(sink.calls.isEmpty(), "a delta alone is not a confirmed status")
                emit(summaryDone("rs_status", 0, 0, status))
                assertEquals(listOf("openThinking#0", "think#0:$status", "close#0"), sink.calls)
                emit(summaryDone("rs_status", 0, 0, status))
                emit(summaryDone("rs_status", 0, 1, next))
                emit(itemDone("rs_status", 0))
                emit(completed)
            }
            val outcome = ResponsesStreamTranslator(context).driveTurn(upstream, sink) as TurnOutcome.Success
            assertEquals("$status\n\n$next", outcome.text.thinkingText)
            assertEquals(
                listOf("openThinking#1", "think#1:\n\n", "think#1:$next", "close#1", "closeAll"),
                sink.calls.drop(3),
            )
        }
    }

    @Test
    fun `completed cutoff parts keep literal comment openers and omit empty placeholders`() = runTest {
        for (literal in listOf("<", "<!", "<!-", "<!-- -->", " ")) {
            val expected = if (literal == "<!-- -->" || literal.isBlank()) emptyList() else listOf(literal)
            val sink = CutoffSink()
            val upstream = flow {
                emit(added("rs_literal", 0))
                emit(delta("rs_literal", 0, literal))
                assertTrue(sink.out.isEmpty(), "cutoff deltas remain held until the completed part")
                emit(summaryDone("rs_literal", 0, 0, literal))
                assertEquals(expected, sink.out, "completed model text must be delivered immediately")
                emit(itemDone("rs_literal", 0))
                emit(completed)
            }
            val outcome = ResponsesStreamTranslator(cutoffCtx()).driveTurn(upstream, sink) as TurnOutcome.Success
            assertEquals(expected, sink.out)
            assertEquals(expected.joinToString(""), outcome.text.thinkingText)
            assertEquals(expected.isNotEmpty(), outcome.text.emittedThinking)
        }
    }

    // Mirror of codex's items.rs pin: deltas ignored, done parts of the active item render
    // atomically with a separator, a done arriving after the next item started is stale.
    @Test
    fun `done parts of the active item render once - deltas and stale dones are dropped`() = runTest {
        val p0 = "Planning the zero-downtime migration steps"
        val p1 = "Designing the dual-write trigger strategy"
        val late = "A late step arriving after the message item"
        val sink = CutoffSink()
        val outcome = ResponsesStreamTranslator(cutoffCtx()).driveTurn(
            listOf(
                added("rs_1", 0),
                delta("rs_1", 0, "partial noise the client must never see"),
                summaryDone("rs_1", 0, 0, p0),
                summaryDone("rs_1", 0, 1, p1),
                itemDone("rs_1", 0),
                added("msg_1", 1, type = "message"),
                summaryDone("rs_1", 0, 2, late),
                completed,
            ).asFlow(),
            sink,
        )
        assertTrue(outcome is TurnOutcome.Success)
        assertEquals(0, sink.out.count { it.contains("partial noise") }, "delta leaked: ${sink.out}")
        assertEquals(1, sink.out.count { it.contains(p0) })
        assertEquals(1, sink.out.count { it.contains(p1) })
        assertEquals(1, sink.out.count { it == "\n\n" }, "one separator between two parts: ${sink.out}")
        assertEquals(0, sink.out.count { it.contains(late) }, "stale done leaked: ${sink.out}")
    }

    // Explicit parity choice (DR-7, 2026-08-30): cutoff summaries are atomic done-event parts.
    // A transport tear before done therefore exposes no fragment; re-anchor gets an empty salvage
    // payload and can restart the original request instead of committing a partial summary.
    @Test
    fun `a stream torn before summary done exposes no partial cutoff text`() = runTest {
        val sink = CutoffSink()
        val outcome = ResponsesStreamTranslator(cutoffCtx()).driveTurn(
            listOf(
                added("rs_torn", 0),
                delta("rs_torn", 0, "an unfinished summary fragment"),
            ).asFlow(),
            sink,
        )

        val failure = outcome as TurnOutcome.Failure
        assertTrue(sink.out.isEmpty(), "cutoff delta leaked before its done event: ${sink.out}")
        assertEquals("", failure.partial?.text?.thinkingText)
        assertFalse(failure.partial?.text?.emittedThinking == true)

        val original = ev("""{"model":"gpt-5.6-sol","input":[],"stream":true}""")
        val retry = ResponsesReanchorPolicy(
            decodeReasoningEnvelope = { null },
        ).continuationForFailure(ReanchorRound(original, failure, attempt = 0))
        assertEquals(original, retry, "empty cutoff salvage must take the verbatim restart route")
    }

    @Test
    fun `an exact within-item done part repeat is suppressed`() = runTest {
        val repeated = "Checking the exact same migration precondition"
        val sink = CutoffSink()
        val outcome = ResponsesStreamTranslator(cutoffCtx()).driveTurn(
            listOf(
                added("rs_repeat", 0),
                summaryDone("rs_repeat", 0, 0, repeated),
                summaryDone("rs_repeat", 0, 0, repeated),
                completed,
            ).asFlow(),
            sink,
        )

        assertTrue(outcome is TurnOutcome.Success)
        assertEquals(1, sink.out.count { it.contains(repeated) }, "within-item repeat leaked: ${sink.out}")
    }

    // The concurrent-restatement shape observed live (2026-08-26 capture): a later item restates
    // the earlier item's parts under its OWN id while active — byte-identical, so the dedup layer
    // kills it — and a part the active filter dropped self-heals through the restatement.
    @Test
    fun `a restatement under the active item is deduped and dropped parts self-heal`() = runTest {
        val p0 = "Planning the zero-downtime migration steps"
        val p1 = "Designing the dual-write trigger strategy"
        val sink = CutoffSink()
        val outcome = ResponsesStreamTranslator(cutoffCtx()).driveTurn(
            listOf(
                added("rs_1", 0),
                summaryDone("rs_1", 0, 0, p0),
                itemDone("rs_1", 0),
                added("rs_2", 1),
                // stale: rs_1 lost the active slot — dropped by the id filter
                summaryDone("rs_1", 0, 1, p1),
                // restated under the ACTIVE item — byte-identical, dedup layer suppresses
                summaryDone("rs_2", 1, 0, p0),
                // p1 was dropped above; its restatement under the active item is genuinely
                // unrendered text and lands exactly once
                summaryDone("rs_2", 1, 1, p1),
                completed,
            ).asFlow(),
            sink,
        )
        assertTrue(outcome is TurnOutcome.Success)
        assertEquals(1, sink.out.count { it.contains(p0) }, "p0 duplicated or lost: ${sink.out}")
        assertEquals(1, sink.out.count { it.contains(p1) }, "p1 duplicated or lost: ${sink.out}")
    }
}
