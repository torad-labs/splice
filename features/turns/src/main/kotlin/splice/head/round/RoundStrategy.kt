// PORT-OF: splice/gateway/head/TurnDriver.kt (the fold/reanchor/single-round dispatch inlined in
// driveOneTurn) @ 86f1411 — invariants unchanged: which runner drives this turn — FoldRunner when
// fold-eligible, the single-round direct path when neither fold nor re-anchor nor search apply, and
// ReanchorRunner otherwise. Its own file (HD-24) is why TurnDriver can stop importing
// FoldRunner/ReanchorRunner directly. Constructed per turn; the two postRound shapes and finish are
// pre-bound closures over the caller's drive/self/turnJob, so this class stays decoupled from them.
package splice.head.round

import kotlinx.serialization.json.JsonObject
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.ProtocolFault
import splice.core.perf.TurnPerf
import splice.core.turn.TurnOutcome
import splice.upstream.FoldPolicy
import splice.upstream.InterceptedRoundPost
import splice.upstream.PostingTurnRow
import splice.upstream.ReanchorPolicy
import splice.upstream.RoundBody
import splice.upstream.RoundBodyInterceptor
import splice.upstream.RoundInterceptor
import splice.upstream.RoundResult
import splice.upstream.sse.WireSink
import splice.upstream.transport.UpstreamEnding

/** Receives the outcomes of the turn's raw posts: each one as it lands when an interceptor may expand them, and all of
 *  them at once when a turn without one ends before its finish. */
internal fun interface RawRoundObserver {
    operator fun invoke(outcome: TurnOutcome)
}

/** The hooks around raw posts, grouped to keep the runner's constructor bounded. */
internal data class RoundInterception(
    val interceptor: RoundInterceptor? = null,
    val rawRoundObserved: RawRoundObserver? = null,
    /** The turn's row, for a round the interceptor leaves streaming past the turn. */
    val postingRow: PostingTurnRow? = null,
    val policy: ToolSurfaceRounds? = null,
)

internal class RoundStrategy(
    private val emitter: WireSink,
    private val runners: RoundRunners,
    private val postRoundToSink: PostRoundToSink,
    private val postRound: PostRound,
    private val interception: RoundInterception = RoundInterception(),
) {
    private val rounds = RoundSplice()

    /** The turn's raw-round accounting, which is told each round's bill once. */
    private val rawRoundObserved = interception.rawRoundObserved?.let { observer ->
        RawRoundObserver { outcome -> observer(rounds.billedOnce(outcome)) }
    }

    /** The rounds this turn posted with no interceptor, in order. */
    private val directRounds = mutableListOf<TurnOutcome>()

    suspend fun run(requestBody: JsonObject, fold: FoldPolicy?, reanchor: ReanchorPolicy?): UpstreamEnding? =
        run(requestBody, fold, reanchor, null)

    /** Null when the turn finished; the ending of a round that never had an outcome, for the turn's boundary. */
    suspend fun run(
        requestBody: JsonObject,
        fold: FoldPolicy?,
        reanchor: ReanchorPolicy?,
        perf: TurnPerf?,
    ): UpstreamEnding? {
        val recovery = observedReanchor(reanchor)
        // a request that asked for silence keeps it: its empty round is never carried on into an answer
        val emptyRetry = runners.emptyRetry(perf, reanchor.takeUnless { AskedSilence().of(requestBody) })
        val interceptedPost = PostRound { body ->
            emptyRetry.post(body, PostRound { intercept(it, emitter, postRound, perf) })
        }
        val interceptedPostToSink = PostRoundToSink { body, sink ->
            intercept(body, sink, PostRound { posted -> postRoundToSink(posted, sink) }, perf)
        }
        var finished = false
        try {
            val ending = if (fold != null) {
                runners.fold(emitter, interceptedPostToSink, recovery).run(requestBody, fold, perf)
            } else if (reanchor == null && !runners.searchesTools()) {
                runners.finishAlone(interceptedPost(RoundBody.Tree(requestBody)))
            } else {
                runners.reanchoring(interceptedPost).run(requestBody, recovery, perf)
            }
            finished = ending == null
            return ending
        } finally {
            // A finished turn's outcome carries the bill of every round before it. An ending, a connection that threw
            // and a cancellation carry none, so the rounds the provider already billed are observed here, once,
            // whichever runner posted them.
            if (!finished) rawRoundObserved?.let { directRounds.forEach(it::invoke) }
        }
    }

    private fun observedReanchor(controller: ReanchorPolicy?): ReanchorPolicy? = controller?.let { policy ->
        ReanchorPolicy { round ->
            policy.continuationForFailure(round)?.also { interception.interceptor?.reanchor(round) }
        }
    }

    private fun observedPost(ordinary: PostRound, perf: TurnPerf?): InterceptedRoundPost =
        ObservedRoundPost(
            postRoundToSink,
            ordinary,
            if (interception.interceptor != null) rawRoundObserved else null,
            perf,
            if (interception.interceptor != null) interception.postingRow else null,
        )

    /** Neither path renders [body]'s text. With no interceptor the round goes straight to the transport,
     *  which wants bytes, and only its outcome is kept, for a turn that ends before its finish.
     *  An interceptor that declares RoundBodyInterceptor reads the body as the head holds it; any other
     *  composes text, so it gets text, rendered here for that round only. */
    private suspend fun intercept(
        body: RoundBody,
        sink: WireSink,
        direct: PostRound,
        perf: TurnPerf?,
    ): RoundResult {
        val policy = interception.policy
        val posted = if (policy == null) {
            intercepted(body, sink, direct, perf)
        } else {
            policy.post(body, sink) { sent, guarded ->
                intercepted(sent, guarded, PostRound { postRoundToSink(it, guarded) }, perf)
            }
        }
        return if (interception.interceptor == null) refusingCustomCalls(posted) else posted
    }

    private suspend fun intercepted(
        body: RoundBody,
        sink: WireSink,
        direct: PostRound,
        perf: TurnPerf?,
    ): RoundResult {
        val interceptor = interception.interceptor ?: return direct(body).also { posted ->
            if (posted is RoundResult.Outcome) directRounds += posted.outcome
        }
        val observed = observedPost(direct, perf)
        return if (interceptor is RoundBodyInterceptor) {
            interceptor.intercept(body, sink, observed)
        } else {
            interceptor.intercept(body.text, sink, observed)
        }
    }

    /** The direct path cannot execute a custom tool call, so a round that returns one ends the turn.
     *  An interceptor owns its own custom calls and never reaches this. */
    private fun refusingCustomCalls(result: RoundResult): RoundResult {
        val outcome = (result as? RoundResult.Outcome)?.outcome
        if (outcome !is TurnOutcome.Success || outcome.handoffs.customCalls.isEmpty()) return result
        val name = outcome.handoffs.customCalls.first().name.ifEmpty { "<unnamed>" }
        return RoundResult.Outcome(
            TurnOutcome.Failure(
                cause = FailureCause.Splice.Protocol(ProtocolFault.DIALECT_UNSUPPORTED),
                at = Position(Moment.MID_CONTENT, streamBegan = true),
                evidence = FailureEvidence("upstream returned an unsupported custom tool call: $name"),
                partial = TurnOutcome.PartialRound(usage = outcome.usage),
            ),
        )
    }
}
