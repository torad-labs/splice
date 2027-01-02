// NEW: modes hooks Phase 2 (modes/README.md, "Hooks"): round-level interceptor for `response` and `on_stop` hooks.
// Composes cleanly with an inner RoundInterceptor (AgentRounds) when both are active on a turn, and is attached ONLY
// when the session has at least one `response` or `on_stop` hook (zero overhead otherwise). Where splice answered calls
// on the way, both hooks are told every round's blocks the client would be sent and none of those calls, and a continue
// carries the calls and their results (docs/specs/harness.md, decision 12, Hooks around the answered calls).
package splice.harness.hook

import kotlinx.serialization.json.JsonObject
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.turn.TurnOutcome
import splice.harness.agent.AgentAsk
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentWire
import splice.harness.threads.AgentPass
import splice.harness.threads.AgentRounds
import splice.harness.threads.AgentTyped
import splice.upstream.InterceptedRoundPost
import splice.upstream.RedirectableRoundPost
import splice.upstream.RoundBody
import splice.upstream.RoundBodyInterceptor
import splice.upstream.RoundBodyPost
import splice.upstream.RoundInterceptor
import splice.upstream.RoundResult
import splice.upstream.sse.WireSink
import splice.upstream.transport.TurnDeclined

// why: bounds `on_stop` Continue loops so a misbehaving hook cannot spin upstream calls indefinitely on one turn.
private const val MAX_ON_STOP_CONTINUES = 8

internal class HookRounds(
    private val session: AgentSession,
    private val hooks: HookRuns,
    private val inner: AgentRounds?,
    next: AgentAsk,
) : RoundInterceptor, RoundBodyInterceptor {
    private val wire = AgentWire()
    private val emit = HookRewriteEmit()
    private val cont = HookContinue(wire, next)

    override suspend fun intercept(bodyJson: String, sink: WireSink, postRound: InterceptedRoundPost): RoundResult =
        intercept(RoundBody.Text(bodyJson), sink, postRound)

    override suspend fun intercept(body: RoundBody, sink: WireSink, postRound: InterceptedRoundPost): RoundResult {
        val state = LoopState(body)
        while (true) {
            when (val step = stepRound(state, sink, postRound)) {
                is Step.Done -> return step.result
                is Step.Again -> state.current = step.body
            }
        }
    }

    private suspend fun stepRound(state: LoopState, sink: WireSink, postRound: InterceptedRoundPost): Step {
        val buffer = HookBufferSink()
        val typed = AgentTyped(buffer, buffer.message)
        val pass = inner?.pass(state.current, typed, postRound, state.produced.toList())
        val posted = pass?.result ?: postDirectly(postRound, state.current, typed)
        val outcome = (posted as? RoundResult.Outcome)?.outcome as? TurnOutcome.Success
        if (outcome == null) {
            buffer.replayInto(sink)
            return Step.Done(posted)
        }
        state.totalOutput += outcome.usage.outputTokens
        val finalOutcome = outcome.copy(usage = outcome.usage.copy(outputTokens = state.totalOutput))
        if (outcome.incomplete) {
            buffer.replayInto(sink)
            return Step.Done(RoundResult.Outcome(finalOutcome))
        }
        val heard = Heard(buffer, pass)
        return applyDecision(decide(heard, state.continues), state, heard, sink, finalOutcome)
    }

    private suspend fun applyDecision(
        decision: RoundDecision,
        state: LoopState,
        heard: Heard,
        sink: WireSink,
        outcome: TurnOutcome.Success,
    ): Step = when (decision) {
        is RoundDecision.Refuse -> Step.Done(refused(decision.mode, decision.reason))
        is RoundDecision.Continue -> {
            state.continues++
            val nextBody = cont.build(state.current, state.produced, heard.messages(decision.blocks), decision.text)
            if (nextBody != null) {
                Step.Again(nextBody)
            } else {
                heard.buffer.replayInto(sink)
                Step.Done(RoundResult.Outcome(outcome))
            }
        }
        is RoundDecision.Replace -> {
            sink.addTextBlock(decision.text)
            Step.Done(RoundResult.Outcome(outcome))
        }
        is RoundDecision.Rewrite -> {
            emit.emit(sink, decision.blocks)
            Step.Done(RoundResult.Outcome(outcome))
        }
        RoundDecision.Pass -> {
            heard.buffer.replayInto(sink)
            Step.Done(RoundResult.Outcome(outcome))
        }
    }

    private suspend fun postDirectly(post: InterceptedRoundPost, body: RoundBody, sink: WireSink): RoundResult =
        when (post) {
            is RoundBodyPost -> post.postInto(body, sink)
            is RedirectableRoundPost -> post.into(body.text, sink)
            else -> post(body.text)
        }

    private suspend fun decide(heard: Heard, continues: Int): RoundDecision {
        val blocks = heard.blocks
        val resp = hooks.phaseTwo.response(session, blocks)
        if (resp is HookRuns.ResponseDecision.Refused) return RoundDecision.Refuse(resp.mode, resp.reason)
        val rewritten = (resp as? HookRuns.ResponseDecision.Rewritten)?.body?.let(emit::blocksOf)
        val currentBlocks = rewritten ?: blocks
        val stopped = !heard.limited && currentBlocks.none(wire::isCall)
        val stopDecision = if (stopped) checkStop(currentBlocks, continues) else null
        return stopDecision ?: rewritten?.let(RoundDecision::Rewrite) ?: RoundDecision.Pass
    }

    private suspend fun checkStop(blocks: List<JsonObject>, continues: Int): RoundDecision? =
        when (val stop = hooks.phaseTwo.onStop(session, blocks, emit.textOf(blocks))) {
            is HookRuns.StopDecision.Refused -> RoundDecision.Refuse(stop.mode, stop.reason)
            is HookRuns.StopDecision.Continue ->
                if (continues < MAX_ON_STOP_CONTINUES) RoundDecision.Continue(stop.text, blocks) else null
            is HookRuns.StopDecision.Replace -> RoundDecision.Replace(stop.text)
            HookRuns.StopDecision.Pass -> null
        }

    private fun refused(mode: String, reason: String): RoundResult =
        RoundResult.Ended(TurnDeclined(FailureCause.Splice.Declined(Decline.ModeRefused(mode, reason))))

    /** One pass as the hooks hear it: its writes held in [buffer], and what [pass] says of it where the turn's rounds
     *  answer calls. */
    private inner class Heard(val buffer: HookBufferSink, private val pass: AgentPass?) {
        /** What the client would be sent. */
        val blocks: List<JsonObject> = pass?.shown ?: buffer.message.blocks()

        /** splice ended the turn at a limit: the model did not stop, and nothing continues it. */
        val limited: Boolean get() = pass?.limited == true

        fun messages(answer: List<JsonObject>): List<JsonObject> =
            pass?.messages(answer) ?: listOf(wire.message(wire.assistant, answer))
    }

    private data class LoopState(
        var current: RoundBody,
        val produced: MutableList<JsonObject> = mutableListOf(),
        var totalOutput: Long = 0L,
        var continues: Int = 0,
    )

    private sealed class Step {
        data class Done(val result: RoundResult) : Step()
        data class Again(val body: RoundBody) : Step()
    }
}
