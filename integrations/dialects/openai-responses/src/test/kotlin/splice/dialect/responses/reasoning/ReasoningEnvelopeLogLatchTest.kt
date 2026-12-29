// NEW: CMP-002 (review 2026-08-15, follow-up to PT-001) — decodeReasoningEnvelope logged one
// daemon.log line per undecodable redacted_thinking block, no latch. appendRedactedThinking
// (ResponsesRequestBuilder) runs it per block in the client transcript on every non-compact
// replay-on turn, so a transcript carrying several foreign/expired envelopes logged one line per
// block, per turn, for the life of the session — transcript-length-proportional, synchronous,
// inside request building. ResponsesProvider.buildTurn now wraps decodeReasoningEnvelope with a
// per-build latch (same idiom as PassthroughStreamTranslator.unmappedIndexLogged): the anomaly is
// still visible, but at most once per build.
package splice.dialect.responses.reasoning

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ReasoningSettings

class ReasoningEnvelopeLogLatchTest {

    @Test
    fun `several undecodable redacted_thinking blocks log exactly once per build`() = runTest {
        val logs = mutableListOf<String>()
        val replayOn = ReasoningSettings(ReasoningDisplay.TEXT, true, null, null)
        val provider = ReasoningProbeProvider(replayOn) { logs.add(it) }
        // Five foreign/garbled envelopes across two assistant turns in one transcript — none of
        // them base64-decode to the splice-reasoning v1 shape, so all five hit the drop path.
        val body = AnthropicParse.parseAnthropicBody(
            """{"model":"m","messages":[
                {"role":"assistant","content":[
                    {"type":"redacted_thinking","data":"not-a-real-envelope-1"},
                    {"type":"redacted_thinking","data":"not-a-real-envelope-2"},
                    {"type":"redacted_thinking","data":"not-a-real-envelope-3"}
                ]},
                {"role":"user","content":"go on"},
                {"role":"assistant","content":[
                    {"type":"redacted_thinking","data":"not-a-real-envelope-4"},
                    {"type":"redacted_thinking","data":"not-a-real-envelope-5"}
                ]}
            ]}""",
        )
        repeat(2) { provider.buildTurn(body, compact = false, sessionId = null) }

        assertEquals(2, logs.size, "5 undecodable envelopes log once in each build, not once per block: $logs")
        assertTrue(logs.all { "dropped an unusable reasoning envelope" in it }, "$logs")
    }
}
