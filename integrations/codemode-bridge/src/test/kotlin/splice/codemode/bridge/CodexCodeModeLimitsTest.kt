package splice.codemode.bridge

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.core.turn.GatewayCustomCall
import splice.core.turn.TurnOutcome
import splice.upstream.RedirectableRoundPost
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeLimits
import splice.upstream.codemode.CodeModeStep
import splice.upstream.sse.CustomToolSource
import splice.upstream.sse.WireSink

class CodexCodeModeLimitsTest : CodeModeBridgeTestSupport() {
    // Until Dec 24, 2026 a script over 64 KiB ended the turn as lost state, and the model never learned why. The
    // native host takes far longer ones, so a script that embeds a whole file runs like any other.
    @Test
    fun `a script longer than 64 KiB runs whole`() = runTest {
        val script = outer(source = "é".repeat(40_000))
        val runtime = finishing()
        val rounds = ArrayDeque(listOf(calling(script), completedOutcome()))
        val outcome = bridge(runtime).interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(rounds.removeFirst()) }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        assertEquals(listOf(script.input), runtime.sources)
    }

    @Test
    @Timeout(20)
    fun `a streamed script longer than 64 KiB runs whole`() = runBlocking {
        val script = outer(source = "é".repeat(40_000))
        val runtime = finishing()
        val manager = bridge(runtime)
        var posts = 0
        val post = object : RedirectableRoundPost {
            override suspend fun invoke(bodyJson: String): RoundResult = error("redirect required")

            override suspend fun into(bodyJson: String, sink: WireSink): RoundResult {
                if (posts++ > 0) return RoundResult.Outcome(completedOutcome())
                sink.customToolSource(CustomToolSource.Started(outer(source = "")))
                script.input.chunked(8_000).forEach { part ->
                    sink.customToolSource(CustomToolSource.Delta(script.callId, part))
                }
                sink.customToolSource(CustomToolSource.Completed(script))
                return RoundResult.Outcome(calling(script))
            }
        }
        try {
            val outcome = manager.interceptor(turn(), disableParallel = false)
                .intercept(BASE_REQUEST, RecordingSink(), post).turn()
            assertTrue(outcome is TurnOutcome.Success, outcome.toString())
            assertEquals(listOf(script.input), runtime.sources)
        } finally {
            manager.onHeadStop()
        }
    }

    private fun finishing() =
        QueuedRuntime(ArrayDeque(listOf(ArrayDeque(listOf<CodeModeStep>(CodeModeStep.Completed("done"))))))

    private fun calling(script: GatewayCustomCall): TurnOutcome.Success =
        outerOutcome().run { copy(handoffs = handoffs.copy(customCalls = listOf(script))) }

    @Test
    fun `oversized UTF8 result is admitted truncated with the marker and the turn completes`() = runTest {
        val steps = listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done"))
        val runtime = ScriptedRuntime(ArrayDeque(steps))
        val manager = bridge(runtime)
        val sink = RecordingSink()
        manager.interceptor(turn(), disableParallel = false).intercept(BASE_REQUEST, sink) {
            RoundResult.Outcome(outerOutcome())
        }
        val id = sink.tools.single().id
        val oversized = "é".repeat(35_840) // 70 KiB: the Read output Claude Code cannot shrink on request
        val completed = manager.interceptor(turn(id, oversized), disableParallel = false)
            .intercept(requestWithResult(id, oversized), RecordingSink()) {
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(completed is TurnOutcome.Success, completed.toString())
        val admitted = runtime.cell.results.last().single().output
        assertTrue(admitted.encodeToByteArray().size <= CodeModeLimits.MAX_TEXT_BYTES)
        assertTrue(admitted.contains(" [truncated ") && admitted.endsWith(" chars]"), admitted.takeLast(40))
        assertTrue(oversized.startsWith(admitted.substringBefore(" [truncated ")))
        assertEquals(2, runtime.cell.advances)
    }

    @Test
    fun `a result at the exact byte boundary is admitted untouched`() = runTest {
        val steps = listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done"))
        val runtime = ScriptedRuntime(ArrayDeque(steps))
        val manager = bridge(runtime)
        val sink = RecordingSink()
        manager.interceptor(turn(), disableParallel = false).intercept(BASE_REQUEST, sink) {
            RoundResult.Outcome(outerOutcome())
        }
        val id = sink.tools.single().id
        val boundary = "é".repeat(32_768)
        val completed = manager.interceptor(turn(id, boundary), disableParallel = false)
            .intercept(requestWithResult(id, boundary), RecordingSink()) {
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(completed is TurnOutcome.Success)
        assertEquals(boundary, runtime.cell.results.last().single().output)
    }
}
