// PORT-OF: splice/gateway/head/DrivePorts.kt (PostRoundToSink, PostRound, FinishTurn,
// WatchdogTripped, RoundFailureHook, SearchRoundCounter) + splice/gateway/head/TurnDriver.kt
// (RunnerSignals) @ 86f1411 — invariants unchanged: the six round-runner seams these name, plus
// the collaborator bundle that groups four of them for the runners' constructors.
//
// WHY THESE MOVED HERE (HD-24): the round runners (FoldRunner, ReanchorRunner and their
// collaborators) moved into splice.head.round because they are a self-contained state machine
// with zero dependence on TurnDrive/TurnDriver — the runners take only ports. The ports that name
// their seams belong beside the runners, not in the head package that no longer constructs them
// directly. ZeroEventClassifier and MaterializedRequest stayed behind in
// splice.head.turn.DrivePorts.kt: their consumers (WsRoundDriver, RequestMaterializationGate)
// stayed in head, so the port stays with its consumer.
//
// WHY [WatchdogTripped] IS NOT [splice.upstream.WatchdogProbe]. They ask different questions and return
// different types: the SPI's probe returns the [splice.upstream.retry.WatchdogFired] REASON, because a
// translator has to end the stream with the specific budget that blew; this one is a plain boolean
// gate on whether a runner may start another SUCCESS-side round, and on that question no reason it
// could carry would change the answer. Same word in the parameter name, two roles, so two types —
// measured at the seams, not inferred from the name.
//
// DR-7 found the one place where the reason DID change the answer, and the fix was to move that
// path off this port rather than to widen the port: a Failure re-anchor salvages a partial after an
// Idle round-reap but must not after a TotalCap, so [ReanchorContinuation.continuationForFailure]
// stopped consuming this boolean entirely and reads the reason from the SPI. If a third consumer
// ever needs to tell Idle from TotalCap, that is the same signal — take the reason, do not teach
// this boolean to carry one.
package splice.head.round

import splice.core.failure.WaitLine
import splice.core.turn.TurnOutcome
import splice.upstream.ClientGone
import splice.upstream.RoundBody
import splice.upstream.RoundResult
import splice.upstream.sse.WireSink

/**
 * POSTs one round of the turn and returns its honest outcome, or the ending it never had — the FoldRunner
 * variant, which also
 * hands over the sink the round's frames go to.
 *
 * Fold buffers: a truncated round's output is DISCARDED and the next round is re-POSTed with its
 * reasoning replayed, so this may be invoked several times for one client-visible turn and only the
 * terminal round's frames are flushed. The sink parameter is what lets the runner point a round at
 * the buffer rather than at the client, which is the whole mechanism — see [PostRound] for the
 * re-anchor runner's sinkless sibling, which splices rounds onto a LIVE emitter instead.
 */
internal fun interface PostRoundToSink {
    suspend operator fun invoke(body: RoundBody, sink: WireSink): RoundResult
}

/**
 * POSTs one round of the turn and returns its honest outcome — the ReanchorRunner variant.
 *
 * No sink, and the absence is the difference: re-anchor rounds stream straight onto the live
 * emitter, whose seal and monotonic block indices make the spliced rounds one coherent Anthropic
 * message. Nothing to redirect, so nothing to pass.
 */
internal fun interface PostRound {
    suspend operator fun invoke(body: RoundBody): RoundResult
}

/**
 * Ends the turn downstream with its final outcome — called EXACTLY ONCE for a turn that has one, with
 * usage summed across every round.
 *
 * The once is the contract, and it is L3: one honest terminal downstream. A truncated or failed turn
 * must reach it with a Failure, never with a success. A turn whose last round had no outcome
 * ([RoundResult.Ended]) does not come here: the runner returns that ending, and the turn's boundary
 * writes its one terminal.
 */
internal fun interface FinishTurn {
    suspend operator fun invoke(outcome: TurnOutcome)
}

/**
 * Whether the watchdog has already fired on this turn — the gate on starting another SUCCESS-side
 * round. Its two live consumers are [FoldContinuations] (reasoning-continuation fold) and
 * [RoundSplice.searchContinuation] (tool search); both ask more work of a turn whose budget already
 * blew, which is why neither cares WHICH budget blew.
 *
 * A boolean and not a reason: see this file's header. It used to say "a fire never continues; its
 * cancellation owns the turn from that point", which described a watchdog that cancelled the whole
 * TURN. DR-7 made an Idle fire reap one ROUND, so the turn survives its own watchdog and a Failure
 * re-anchor may continue past one — that path no longer consults this port at all. What is left
 * true is narrower and still worth a gate: a runner between rounds must not issue one more upstream
 * request for MORE output on a turn that has already run out of budget.
 */
internal fun interface WatchdogTripped {
    operator fun invoke(): Boolean
}

/**
 * The health hook for a round failure the runner ABSORBED — a round that failed and was retried or
 * spliced over rather than surfacing to the client.
 *
 * It exists precisely because those failures are invisible downstream: without it a head can fail
 * every round and still report healthy turns. Not a decision — the runner has already chosen to
 * absorb the failure by the time this is called.
 */
internal fun interface RoundFailureHook {
    operator fun invoke(failure: TurnOutcome.Failure)
}

/**
 * Records how many search-continuation rounds this turn ran — the expected-delta instrument.
 *
 * Stamped as an ABSOLUTE count rather than incremented, which is the property that makes it usable
 * as verification: a turn that never searched records nothing at all, and a turn that did records
 * exactly N, so an unmoved counter is evidence rather than ambiguity.
 */
internal fun interface SearchRoundCounter {
    operator fun invoke(rounds: Int)
}

/**
 * Records one SPENT re-anchor — the round was re-POSTed from its own salvage (V4-116) — and says
 * whether that re-POST was the request VERBATIM ([fromScratch], nothing visible had been salvaged)
 * or a continuation from the partial answer.
 *
 * ONE PARAMETER, and it is the runner's own fact: the runner is the only place that holds both the
 * body it posted and the body coming back, so the comparison cannot be made anywhere else. The
 * SILENCE that triggered the re-anchor is still not here, for the same reason read the other way —
 * only the watchdog knows it, and the wiring site already holds the watchdog. Each side reports what
 * it alone can see, and neither is taught a fact it would have to guess at.
 *
 * Called once per continuation the loop actually spends, so the count cannot exceed the controller's
 * budget and cannot count an attempt that was never made.
 */
internal fun interface ReanchorSpentHook {
    operator fun invoke(fromScratch: Boolean)
}

/**
 * Tells the turn that a round failed and is being recovered: the failure it met and what the turn does next
 * (failure-handling slice 2). The runner says only that. Whether a person sees a line, and its words, belong to the
 * turn's wire and voice, which show one line per recovery episode (final-design.md section 8, "Lines from waits").
 */
internal fun interface Recovering {
    suspend operator fun invoke(wait: WaitLine)
}

/** Once an agent tool starts, even a hidden round with no visible reply may already have had an effect. */
internal class AgentToolProgress {
    @Volatile var started = false
        private set

    fun markStarted() {
        started = true
    }
}

/** Shared per-loop collaborators for the round runners: liveness gates + the health hook for
 *  absorbed failures (one construction site in TurnDriveFactory.assembleDrive — the policies never
 *  drift apart). */
internal data class RunnerSignals(
    val watchdogFired: WatchdogTripped = WatchdogTripped { false },
    val clientGone: ClientGone = ClientGone { false },
    val onRoundFailure: RoundFailureHook = RoundFailureHook {},
    /** Search-continuation counter sink — the expected-delta instrument. Stamped as an absolute
     *  count, so a turn that never searched records nothing and a turn that did records exactly N. */
    val onSearchRound: SearchRoundCounter = SearchRoundCounter {},
    /** V4-116: the evidence-row sink — one call per re-anchor the turn SPENT. Defaulted to a no-op so
     *  every existing construction (tests included) is unchanged, and so a turn that never
     *  re-anchors records nothing rather than a zero. */
    val onReanchor: ReanchorSpentHook = ReanchorSpentHook {},
    /** Failure-handling slice 2: where a runner tells the turn it is recovering a failed round. A no-op by default,
     *  like the hooks above, so a turn built without a wire tells nobody. */
    val recovering: Recovering = Recovering {},
    val agentTool: AgentToolProgress = AgentToolProgress(),
)
