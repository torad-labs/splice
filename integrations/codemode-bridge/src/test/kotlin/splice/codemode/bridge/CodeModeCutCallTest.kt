// NEW: a round the output cap cut inside a call, as code mode keeps it and reports it.
package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.stream.CodeModeOutcomeAccumulator
import splice.core.turn.ResponseShape
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.upstream.RoundResult

internal class CodeModeCutCallTest : CodeModeBridgeTestSupport() {
    /** The exec call GPT had written when the cap ended the round; nothing runs it, so nothing answers it. */
    private fun cutOutcome() = TurnOutcome.Success(
        hasToolUse = false,
        incomplete = true,
        usage = Usage(),
        shape = ResponseShape(callCut = true),
        handoffs = RoundHandoffs(nativeOutput = listOf(outer("cut-exec").raw)),
    )

    @Test
    fun `the next request does not carry the exec call of a round the cap cut`() = runTest {
        val manager = bridge(QueuedRuntime(ArrayDeque()))
        val start = """{"role":"developer","content":"s"},{"role":"user","content":"start"}"""
        manager.interceptor(turn(), disableParallel = false)
            .intercept("""{"input":[$start]}""", RecordingSink()) { RoundResult.Outcome(cutOutcome()) }

        var posted = ""
        manager.interceptor(turn(), disableParallel = false).intercept(
            """{"input":[$start,{"role":"user","content":"go on"}]}""",
            RecordingSink(),
        ) {
            posted = it
            RoundResult.Outcome(completedOutcome())
        }
        val said = CodexCodeModeHistoryCodec(Json).root(posted)?.second.orEmpty()
            .map { it.jsonObject["content"]?.jsonPrimitive?.content }
        assertEquals(listOf("s", "start", "go on"), said)
    }

    @Test
    fun `a cut after an earlier script round still reaches the client as a cut`() {
        val rounds = CodeModeOutcomeAccumulator()
        rounds.absorb(completedOutcome())
        val merged = rounds.finish(cutOutcome()) as TurnOutcome.Success
        assertTrue(merged.shape.callCut)
    }
}
