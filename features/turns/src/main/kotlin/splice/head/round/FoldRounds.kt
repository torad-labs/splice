// PORT-OF: splice/gateway/head/TurnDriver.kt (FoldRunner.continuationForFailedRound,
// FoldRunner.finalize) @ 86f1411 — invariants unchanged: the re-anchor-continuation check
// FoldRunner.run dispatches through, the [continuations] it asks first, and the single finalization.
// Split into its own class (HD-24) so FoldRunner.kt stays the loop only.
package splice.head.round

import kotlinx.serialization.json.JsonObject
import splice.core.failure.ClientWire
import splice.core.failure.Recovery
import splice.core.failure.WaitLine
import splice.core.turn.TurnOutcome
import splice.head.transport.PlannedClose
import splice.head.wire.BufferingWireSink
import splice.upstream.ReanchorPolicy
import splice.upstream.ReanchorRound
import splice.upstream.RetryNotice
import splice.upstream.ToolSearchPolicy
import splice.upstream.transport.HeaderRedaction

internal class FoldRounds(
    private val key: String,
    private val log: RetryNotice,
    private val signals: RunnerSignals,
    private val finish: FinishTurn,
    /** The turn's steps: a fold round that fails mid-stream is a REANCHOR like any other, on the turn's one ledger
     *  (final-design.md section 8). */
    private val steps: RoundSteps,
    private val reanchor: ReanchorPolicy? = null,
    toolSearch: ToolSearchPolicy? = null,
) {
    private val rounds = RoundSplice()

    /** The fold-continuation and search-continuation checks. */
    val continuations = FoldContinuations(key, log, signals, toolSearch, rounds, steps)

    /** The fold re-anchor: round [attempt] (zero-based) died mid-stream and goes on, from its salvage or, when
     *  [fromScratch], as the request it was. The turn's row counts it, whatever ended the round. The journal names the
     *  attempt; the turn is told the failure, which a person reads as the episode's line (slice 2). */
    suspend fun noteReanchor(attempt: Int, failure: TurnOutcome.Failure, fromScratch: Boolean) {
        signals.onReanchor(fromScratch)
        // A planned socket rotation is no failure the person needs to hear of (2026-11-10).
        if (PlannedClose.isRotation(failure.cause)) {
            val why = HeaderRedaction.redactText(failure.evidence.message)
            log("[$key] fold socket rotation ${attempt + 1}: $why; continuing on a fresh socket\n")
            return
        }
        val type = ClientWire.ownType(failure.cause).wireName
        log("[$key] fold re-anchor ${attempt + 1}: $type mid-round; retrying\n")
        signals.recovering(WaitLine(failure.cause, Recovery.Resume))
    }

    /** Health for the rounds this fold absorbed, once the turn ends on something other than a failure. */
    fun reportAbsorbed(failures: List<TurnOutcome.Failure>) = failures.forEach(signals.onRoundFailure::invoke)

    /** The request that carries a failed round on, with the engine's step for it; null when the head's re-anchor rule
     *  cannot carry it on from what arrived or the engine ends the turn there. */
    fun continuationForFailedRound(outcome: TurnOutcome, body: JsonObject, attempt: Int): FailureContinuation? {
        val failure = outcome as? TurnOutcome.Failure ?: return null
        // DR-7: the watchdog veto is GONE; clientGone stays. A watchdog fire used to end the
        // turn here unconditionally, which made the salvage above unreachable by construction.
        // A stalled round is exactly the case worth continuing — the client is still listening
        // and the round left real reasoning behind. A client that HAS gone is still never
        // continued: there is nobody to continue for.
        if (reanchor == null || signals.clientGone()) return null
        val stripped = failure.copy(partial = failure.partial?.let { it.copy(text = it.text.copy(bodyText = "")) })
        return reanchor.continuationForFailure(ReanchorRound(body, stripped, attempt))?.let { next ->
            steps.recovery(failure)?.let { FailureContinuation(next, failure, it) }
        }
    }

    /** The engine's step for [retry] taken: its budget spent in the turn's ledger, then its wait. */
    suspend fun take(retry: FailureContinuation) = steps.take(retry.step, retry.failure.cause, retry.failure.at)

    /** The turn's one finish, [summed] being the usage of every round: a success carries it whole, and any other
     *  outcome the tokens its rounds billed (DR-124). */
    suspend fun finalize(
        outcome: TurnOutcome,
        buffer: BufferingWireSink,
        salvaged: List<TurnOutcome.PartialRound>,
        summed: RoundUsage,
    ) {
        if (outcome is TurnOutcome.Success) {
            buffer.flush()
            finish(rounds.mergedAcrossRounds(outcome.copy(usage = summed.toUsage()), salvaged))
        } else {
            // a failed/abandoned round has no honest final output to flush — drop the buffer, then
            // emit the round's real (error/abandon) outcome. Never a fabricated clean stop (L3).
            buffer.dropAll()
            finish(rounds.withFailureSalvage(outcome, summed))
        }
    }
}
