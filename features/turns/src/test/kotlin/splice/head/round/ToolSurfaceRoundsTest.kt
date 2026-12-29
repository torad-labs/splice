// NEW: a disallowed tool call the policy answers with a tool error is a request the provider billed, so its usage stays
// on the turn when the round after it fails partway. It was put beside the failed round's own report, which is read
// first, and the turn's row then showed that round alone.
package splice.head.round

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.Stall
import splice.core.perf.TurnPerf
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.TurnMeta
import splice.core.turn.TurnOutcome
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.Usage
import splice.head.admission.admittedSlot
import splice.head.surface.ToolErrorContinuation
import splice.head.testVoice
import splice.head.turn.TurnInputs
import splice.head.turn.TurnSlot
import splice.head.wire.CollectingTerminal
import splice.head.wire.UsagePayloadBuilder
import splice.upstream.BuiltTurn
import splice.upstream.RoundBody
import splice.upstream.RoundResult
import splice.upstream.retry.InflightGate
import splice.upstream.retry.LiveLimit

class ToolSurfaceRoundsTest {
    private val request = buildJsonObject { put("messages", JsonArray(emptyList())) }

    @Test
    fun `a round that fails after a rejected tool call keeps the rejected round's usage`() = runTest {
        val rejected = Usage(inputTokens = 100, outputTokens = 3)
        val failed = Usage(inputTokens = 120, outputTokens = 7)
        var posts = 0
        val result = rounds().post(RoundBody.Tree(request), sink()) { _, guarded ->
            if (++posts == 1) {
                guarded.closeBlock(guarded.openTool("toolu_1", "Bash"))
                RoundResult.Outcome(TurnOutcome.Success(hasToolUse = true, incomplete = false, usage = rejected))
            } else {
                RoundResult.Outcome(tornAfter(failed))
            }
        }

        assertEquals(2, posts, "the rejected call was answered and the model asked again")
        val outcome = (result as RoundResult.Outcome).outcome
        val ended = RoundSplice().withFailureSalvage(outcome, RoundUsage()) as TurnOutcome.Failure
        assertEquals(rejected.followedBy(failed), ended.salvagedUsage)
    }

    @Test
    fun `a denied call of a torn attempt is not reported beside the clean answer`() = runTest {
        val client = sink()
        var posts = 0
        val result = rounds().post(RoundBody.Tree(request), client) { _, guarded ->
            posts++
            guarded.roundBegins()
            guarded.closeBlock(guarded.openTool("toolu_1", "Bash"))
            guarded.discard()
            guarded.addTextBlock("done")
            RoundResult.Outcome(TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage()))
        }

        val outcome = (result as RoundResult.Outcome).outcome as TurnOutcome.Success
        assertEquals("", outcome.text.bodyText, "no tool policy error is added")
        assertEquals(1, posts, "the clean answer is not asked again")
        client.emitTerminal(hasToolUse = outcome.hasToolUse, incomplete = outcome.incomplete, usage = outcome.usage)
        val shown = Json.parseToJsonElement("""[{"type":"text","text":"done"}]""")
        assertEquals(shown, client.responseBody()["content"], "the client gets the clean answer and nothing else")
    }

    private fun tornAfter(usage: Usage) = TurnOutcome.Failure(
        cause = FailureCause.Path.Stalled(Stall.IDLE),
        at = Position(Moment.MID_CONTENT, streamBegan = true),
        evidence = FailureEvidence("mid-stream death"),
        partial = TurnOutcome.PartialRound(usage = usage),
    )

    private suspend fun rounds() = ToolSurfaceRounds(
        ActiveToolSurface(
            ToolSurfacePolicy(
                denyTools = listOf("Bash"),
                disallowedCallMode = DisallowedToolCallMode.RETURN_TOOL_ERROR,
            ),
            policyDigest = "digest",
        ),
        ToolErrorContinuation(inputs()),
        statusGate = null,
    )

    private fun sink() = CollectingTerminal("m", UsagePayloadBuilder { buildJsonObject { } }, voice = testVoice)

    private suspend fun inputs() = TurnInputs(
        built = BuiltTurn(
            requestBody = request,
            meta = TurnMeta(
                compact = false,
                reasoning = TurnReasoning(
                    showReasoning = ReasoningDisplay.TEXT,
                    effort = "high",
                    summary = "detailed",
                    budgetTokens = null,
                ),
                route = TurnRoute(
                    stream = false,
                    originalModel = "claude-anthropic--m",
                    upstreamModel = "m",
                    clientMaxTokens = 100,
                ),
            ),
        ),
        slot = TurnSlot(InflightGate(LiveLimit { 1 }).admittedSlot()) {},
        t0 = 0,
        perf = TurnPerf(),
        trace = null,
        voice = testVoice,
    )
}
