// F141 (review #94): the redacted-path CX-09 contract. Lives outside ResponsesStreamTranslatorTest
// because that class sits AT detekt's LargeClass ceiling — any new test there trips the gate.
package splice.dialect.responses.stream

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.TurnOutcome

class ResponsesRedactedEmissionTest {

    @Test
    fun `encrypted-only history is retained without claiming the client saw thinking`() = runTest {
        val sink = RecordingSink()
        val outcome = ResponsesStreamTranslator(ctx(emit = true, collect = true)).driveTurn(
            listOf(
                ev(
                    """{"type":"response.output_item.done","output_index":0,
                       "item":{"type":"reasoning","id":"rs_1","encrypted_content":"blob"}}""",
                ),
                completed,
            ).asFlow(),
            sink,
        )
        assertFalse(
            (outcome as TurnOutcome.Success).text.emittedThinking,
            "encrypted history is not readable thinking",
        )
        assertTrue(outcome.handoffs.reasoningEnvelopes.isNotEmpty())
        assertFalse(outcome.shape.messageClosed, "stored reasoning cannot claim that a message completed")
        assertFalse(outcome.shape.endedInReasoning, "an empty terminal remains subject to the empty-answer policy")
        assertFalse(sink.calls.any { it.startsWith("redacted:") || it.startsWith("openThinking") })
    }

    // CX-18/CX-09 retirement (2026-09-21): the two arms below were MISSING, found by mutation
    // rather than by reading. `state.emittedThinking = true` has three write sites in this dialect
    // — ResponsesReasoningReplay.kt:22 (the redacted path, above) and ResponsesReasoningFold.kt's
    // ensureThinkingBlock and appendLateReasoning. Neutering BOTH fold sites left every responses
    // arm green; only the wall's substring token held them, and it is satisfied by any ONE of the
    // three spellings existing anywhere in its file list. A denominator taken from the write sites
    // rather than from the tests is what surfaced it.

    @Test
    fun `a streamed reasoning summary sets emittedThinking - the fold delta path`() = runTest {
        val sink = RecordingSink()
        val outcome = ResponsesStreamTranslator(ctx(collect = true)).driveTurn(
            listOf(
                ev(
                    """{"type":"response.reasoning_summary_text.delta","output_index":0,
                       "item_id":"rs_1","delta":"weighing the options"}""",
                ),
                completed,
            ).asFlow(),
            sink,
        )
        assertTrue(
            (outcome as TurnOutcome.Success).text.emittedThinking,
            "a thinking block opened by ensureThinkingBlock reached the sink: calls=${sink.calls}",
        )
        assertTrue(
            sink.calls.any { it.startsWith("openThinking#") },
            "the arm must go through the sink, not merely set a flag: calls=${sink.calls}",
        )
    }

    @Test
    fun `late reasoning on a completed item sets emittedThinking - the fold late path`() = runTest {
        val sink = RecordingSink()
        val outcome = ResponsesStreamTranslator(ctx(collect = true)).driveTurn(
            listOf(
                ev(
                    """{"type":"response.output_item.done","output_index":0,
                       "item":{"type":"reasoning","id":"rs_1",
                       "summary":[{"type":"summary_text","text":"late but delivered"}]}}""",
                ),
                completed,
            ).asFlow(),
            sink,
        )
        assertTrue(
            (outcome as TurnOutcome.Success).text.emittedThinking,
            "reasoning that only arrives with the item terminal still reached the client: calls=${sink.calls}",
        )
        assertTrue(
            sink.calls.any { it.startsWith("openThinking#") },
            "the late path must open a thinking block: calls=${sink.calls}",
        )
    }
}
