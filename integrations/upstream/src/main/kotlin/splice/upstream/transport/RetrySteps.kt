// NEW: failure-handling slice 4, in place of TransportSteps.kt. RetryEngine's steps, run for one post: every failure a
// send meets (an answer the head's reader read, a transport error, a stream torn before the client saw a frame) is
// asked of the engine with where the turn stood and the turn's one ledger, and the step it answers is taken here: a
// wait through the turn's waits, one token exchange, a move to another login, or the post's ending. Nothing here
// counts or plans a retry of its own: what a step spends is recorded in the ledger, which the engine reads.
package splice.upstream.transport

import splice.core.auth.Credentials
import splice.core.auth.LoginAnswer
import splice.core.auth.RefreshOutcome
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Lift
import splice.core.failure.LoginOwner
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.Tear
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerfTiming
import splice.core.util.Cancellables
import splice.core.util.ERR_SNIPPET
import splice.core.util.WallClock
import splice.upstream.retry.Exchange
import splice.upstream.retry.HoldAsk
import splice.upstream.retry.HoldEnd
import splice.upstream.retry.HoldMoves
import splice.upstream.retry.How
import splice.upstream.retry.MAX_AMENDS
import splice.upstream.retry.MAX_ATTEMPTS_OUTSIDE_HOLDS
import splice.upstream.retry.RetryEngine
import splice.upstream.retry.RetryStep
import splice.upstream.retry.Spend
import splice.upstream.retry.TurnFacts
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException

internal class RetrySteps(
    private val budget: RetryBudget,
    private val wall: WallClock,
    private val transportFailures: TransportFailures,
) {
    private val endings = RetryEndings()

    /** A stored exhausted-window refusal still permits a safe pool handoff. Reading it never renews its horizon. Where
     *  no login can take the turn and its re-send goes on under a model with room, it ends as that re-send (Nov 17,
     *  2026): a turn moved onto a login held for its model, after the one it was on was refused, never ends there. */
    fun retainedLimit(cause: FailureCause.Provider.Limited, ctx: PostContext, state: RetryState): LoopStep<Nothing> {
        val evidence =
            FailureEvidence("the credential's bounded cooldown retains a terminal limit", said = cause.said?.text)
        val moment = if (ctx.recovery.clientFrameEmitted()) Moment.MID_CONTENT else Moment.BEFORE_COMMIT
        val at = Position(moment, streamBegan = false)
        val step = next(cause, at, ctx, state)
        val moves = ctx.limits.movesFrom(cause, (cause.lift as? Lift.At)?.at, at)
            .takeIf { step != RetryStep.SwitchLogin }
        val failure = UpstreamFailed(cause, evidence, state.ledger.attempts, outlasted = moves)
        return LoopStep.Done(
            if (step == RetryStep.SwitchLogin) UpstreamPost.Refused(failure) else UpstreamPost.Ended(failure),
        )
    }

    /** An answer that failed, as the head's reader read it. The dialect's own repair of a request it built comes
     *  first, once per turn (the engine's amend budget): stale reasoning left out, a tool surface the provider refused
     *  dropped. Otherwise the engine says what follows, from where the turn stood: before the client saw a frame, or
     *  after it, when no other login may take the turn. */
    suspend fun failed(
        ctx: PostContext,
        failed: RetryOutcome.Failed,
        bodyJson: String,
        state: RetryState,
    ): LoopStep<Nothing> {
        val bare = (failed.cause as? FailureCause.Provider.Limited)?.isBare == true
        if (failed.limited && !bare) state.cooldown.attributeLimit()
        state.lastErr = failed
        state.lastThrown = null
        state.lastTear = null
        amended(ctx, failed, bodyJson, state)?.let { return it }
        val cause = askedAs(ctx, failed)
        val moment = if (ctx.recovery.clientFrameEmitted()) Moment.MID_CONTENT else Moment.BEFORE_COMMIT
        val at = Position(moment, streamBegan = false)
        val step = next(cause, at, ctx, state)
        // a bare limit is read on its login only where the turn stays on it (RetryLedger.bareMet)
        if (bare && state.ledger.bareMet(stays = step != RetryStep.SwitchLogin)) state.cooldown.attributeLimit()
        RetryNotes.failed(ctx, failed, step, state)
        return take(step, Asked(cause, at, failed), ctx, state)
    }

    /** A transport error. Once the client saw a frame it is the head's round runner's to recover, and it goes up as
     *  the error it is; before that, a path that broke before any answer, or a stream torn after its handoff, is
     *  asked of the engine, and its ending is the error itself, which the head reads (TransportFaults). */
    suspend fun thrown(e: Throwable, ctx: PostContext, streamHandedOff: Boolean, state: RetryState): LoopStep<Nothing> {
        // A stream the client saw a frame of is the round runner's; one that failed for a reason that is no tear is
        // the failure it is; and a cancellation is nobody's to plan.
        val recoverable = !ctx.recovery.clientFrameEmitted() && transportFailures.isRetryableTransport(e)
        val mine = !streamHandedOff || recoverable
        if (e is CancellationException || !mine) throw e
        val cause = if (streamHandedOff) TORN_BEFORE_CLIENT else TransportFaults.of(e, local = false)
        val asked = Asked(cause, Position(Moment.BEFORE_COMMIT, streamBegan = false))
        val step = next(cause, asked.at, ctx, state)
        if (step !is RetryStep.Again || step.how != How.SAME) throw e
        // A stream torn after its handoff is sent fresh, never as a send that may have reached the provider twice.
        val phase = transportFailures.phaseOf(e).takeUnless { streamHandedOff }
        RetryNotes.thrown(e, ctx, state, phase)
        state.lastThrown = e
        state.lastTear = null
        val kind = if (phase == TransportFailurePhase.POST_SEND) RetryKind.POST_SEND else RetryKind.ORDINARY
        return sendAgain(step, asked, ctx, state, kind)
    }

    /** A stream the handler read torn before the client saw a frame: sent fresh while the engine allows it, and
     *  otherwise ended as the tear it is. Every such tear is asked of the engine, whatever its class: the handler
     *  already said it was the upstream's stream that broke. OkHttp names a body cut before its end by an
     *  EOFException or a ProtocolException, not a socket error, and a provider that closed right after its 200's
     *  headers ended the turn on one attempt while only the socket's own classes were asked. */
    suspend fun torn(e: IOException, ctx: PostContext, state: RetryState): LoopStep<Nothing> {
        val ended = LoopStep.Done(UpstreamPost.Ended(StreamTornBeforeClient(e)))
        if (ctx.recovery.clientFrameEmitted()) return ended
        val asked = Asked(TORN_BEFORE_CLIENT, Position(Moment.BEFORE_COMMIT, streamBegan = false))
        val step = next(asked.cause, asked.at, ctx, state)
        if (step !is RetryStep.Again || step.how != How.SAME) return ended
        ctx.onRetry(
            "stream torn before first client frame, reissue ${state.ledger.attempts}/$MAX_ATTEMPTS_OUTSIDE_HOLDS: " +
                "${e::class.simpleName} ${TransportFaultLine.of(e, ctx.target).take(ERR_SNIPPET)}",
        )
        state.lastTear = StreamTornBeforeClient(e)
        state.lastThrown = null
        return sendAgain(step, asked, ctx, state, RetryKind.ORDINARY)
    }

    /** The post's own give-up, before an attempt: its deadline or the turn's wait was spent. It ends with the last
     *  failure it met: a transport error is thrown as it was, a torn stream ends as the tear, and an answer as read. */
    fun gaveUp(ctx: PostContext, state: RetryState): LoopStep<Nothing> {
        state.lastThrown?.let { throw it }
        state.lastTear?.let { return LoopStep.Done(UpstreamPost.Ended(it)) }
        return endings.done(state.lastErr, null, state, ctx)
    }

    private fun next(cause: FailureCause, at: Position, ctx: PostContext, state: RetryState): RetryStep {
        val facts = TurnFacts(
            pooled = ctx.pooled,
            // The account handoff knows which login is free: a pooled post hands the turn to it, and holds where none is.
            freeLogin = ctx.pooled && ctx.limits.otherLoginFree?.invoke(cause) != false,
            warmWaitLeftMs = state.warmWaitLeftMs(ctx),
            // The head's round runner continues a cut answer; a post never does.
            continuesReasoning = false,
            canContinue = false,
            deadlines = TurnFacts.Deadlines(
                minOf(budget.leftMs(ctx, state.t0), state.retry.waits.holdWallLeftMs()),
                state.retry.waits.holdWallLeftMs(),
                noHold = state.retry.waits.noHold,
            ),
            earliestLift = null,
        )
        val now = Instant.ofEpochMilli(wall())
        state.ledger.metAfterHold(now)
        return RetryEngine.next(cause, at, state.ledger, facts, now)
    }

    /** What the engine is asked about [failed]: a credential this provider named dead behind another status, which a
     *  renewal can change, is asked as splice's own login refused (ProviderDeviation.deadCredential); any other answer
     *  as its reader read it. */
    private fun askedAs(ctx: PostContext, failed: RetryOutcome.Failed): FailureCause {
        val renewable = failed.deadCredential && ctx.auth.allowRefreshAfterFailure(deadCredential = true)
        return if (renewable) FailureCause.Provider.AuthRejected(LoginOwner.SPLICE, failed.cause.said) else failed.cause
    }

    private suspend fun take(step: RetryStep, asked: Asked, ctx: PostContext, state: RetryState): LoopStep<Nothing> =
        when (step) {
            is RetryStep.Again -> when (step.how) {
                How.SAME -> sendAgain(step, asked, ctx, state, RetryKind.ORDINARY)
                How.REFRESH_LOGIN -> renew(step, asked, ctx, state)
                // Stale reasoning the dialect could not leave out, and the continuations only a round runner makes.
                How.AMEND_REASONING, How.REANCHOR, How.CONTINUE_REASONING, How.FOLD_CONTINUE ->
                    endings.done(asked.failed, null, state, ctx)
            }
            RetryStep.SwitchLogin -> LoopStep.Done(UpstreamPost.Refused(endings.moved(asked.failed, state, ctx)))
            is RetryStep.End -> endings.end(asked.failed, ctx.limits.ending(step.cause, asked.at), state, ctx)
            is RetryStep.Hold -> hold(step, asked, ctx, state)
            RetryStep.Keep -> endings.done(asked.failed, null, state, ctx)
        }

    /** A hold, kept by the turn's waits (failure-handling slice 5): the request goes again when it ends on a reset, a
     *  probe or a wake; a login that joined takes the turn where the account handoff can move it; the session's wall
     *  and the hold's seven days end the turn as the hold it was. A reset that passed without its cause lifting was
     *  counted before the engine chose this hold (RetryLedger.metAfterHold), so it ends the third. */
    private suspend fun hold(
        step: RetryStep.Hold,
        asked: Asked,
        ctx: PostContext,
        state: RetryState,
    ): LoopStep<Nothing> {
        // No hold begins for a model another one stands in for: the turn's re-send goes on under it (Nov 17, 2026).
        val moves = ctx.limits.movesFrom(asked.cause, step.until, asked.at)
        if (moves != null) return endings.done(asked.failed, moves, state, ctx)
        val ledger = state.ledger
        val now = wall()
        ledger.held(step, now, asked.cause)
        val since = ledger.heldSinceMs ?: now
        val exits = HoldMoves(ctx.limits.otherLoginFree, ctx.limits.otherModelRoom)
        val ask = HoldAsk(asked.cause, asked.at, step.until, step.probes, ledger.login, since, exits)
        return when (val end = state.retry.waits.hold(ask)) {
            HoldEnd.RESUME -> {
                state.pendingRetry = RetryKind.ORDINARY
                LoopStep.Continue
            }
            HoldEnd.LOGIN_JOINED -> LoopStep.Done(UpstreamPost.Refused(endings.ended(asked.failed, null, state, ctx)))
            HoldEnd.WALL, HoldEnd.MODEL_ROOM, HoldEnd.MAX_HOLD -> {
                val reset = if (end == HoldEnd.WALL) step.handoffReset else step.until
                val outlasted = FailureCause.Splice.HoldOutlasted(checkNotNull(end.outlast), asked.cause, reset)
                endings.done(asked.failed, ctx.limits.ending(outlasted, asked.at), state, ctx)
            }
            HoldEnd.UNSUPPORTED, HoldEnd.CLIENT_GONE -> endings.done(asked.failed, null, state, ctx)
        }
    }

    /** A login on file whose token expired and whose renewal failed before anything was sent (LoginAnswer.Unrenewed):
     *  asked of the engine as splice's own login refused, its renewal begun and its one exchange ended as [answer]'s. A
     *  token endpoint that could not answer is asked again 2 s and then 4 s later; anything else moves the turn to
     *  another login or ends it as the refused login it is, never as "no login" (audit, Nov 9, 2026). */
    suspend fun unrenewed(answer: LoginAnswer.Unrenewed, ctx: PostContext, state: RetryState): LoopStep<Nothing> {
        val outcome = answer.outcome
        val cause = FailureCause.Provider.AuthRejected(LoginOwner.SPLICE)
        val evidence =
            FailureEvidence("the login's token expired and could not be renewed (${outcome::class.simpleName})")
        val moment = if (ctx.recovery.clientFrameEmitted()) Moment.MID_CONTENT else Moment.BEFORE_COMMIT
        val asked = Asked(cause, Position(moment, streamBegan = false), RetryOutcome.Failed(cause, evidence))
        // Nothing was sent: a later exchange is asked about the token the lookup failed to renew, never about one an
        // earlier send of this post carried, nor the one the login served last, which another turn's renewal moves.
        state.sentCredentials = answer.held
        state.ledger.took(RetryStep.Again(0L, How.REFRESH_LOGIN), cause)
        state.ledger.exchanged(exchange(ctx, state, asked.failed, outcome))
        return take(next(cause, asked.at, ctx, state), asked, ctx, state)
    }

    /** The step's wait, through the turn's waits, then the same request again. A wait a limit or a spent account
     *  asks for is spent from the warm session's own allowance, so the engine reads what is left of it. */
    private suspend fun sendAgain(
        step: RetryStep.Again,
        asked: Asked,
        ctx: PostContext,
        state: RetryState,
        kind: RetryKind,
    ): LoopStep<Nothing> {
        val cause = asked.cause
        val warm = cause is FailureCause.Provider.Limited || cause is FailureCause.Provider.NeedsPayment
        if (warm) ctx.limits.warmWait?.spend(step.afterMs)
        state.ledger.took(step, cause)
        if (step.afterMs > 0L) ctx.timedBackoff { state.retry.waits.wait(step.afterMs, cause, asked.at) }
        state.pendingRetry = kind
        return LoopStep.Continue
    }

    /** One token exchange per renewal step: renewed, the request goes again at once, on no attempt of its own; not
     *  renewed, the engine is asked again before anything is sent, and says whether to exchange again, move or end. */
    private suspend fun renew(
        first: RetryStep.Again,
        asked: Asked,
        ctx: PostContext,
        state: RetryState,
    ): LoopStep<Nothing> {
        state.ledger.took(first, asked.cause)
        if (first.afterMs > 0L) ctx.timedBackoff { state.retry.waits.wait(first.afterMs, asked.cause, asked.at) }
        val outcome = exchange(ctx, state, asked.failed, refused = state.sentCredentials)
        state.ledger.exchanged(outcome)
        if (outcome == Exchange.RENEWED) return LoopStep.Continue
        return take(next(asked.cause, asked.at, ctx, state), asked, ctx, state)
    }

    /** A renewal with no answer behind it names no dead credential: only an answer the reader read can. One exchange
     *  per step: a token endpoint that could not answer (a 429, a 5xx or a send that threw) is unavailable, which the
     *  engine asks again 2 s and then 4 s later; any other failure refused the login. [known] is an exchange the login
     *  lookup already made ([unrenewed]), read the same way and never made twice. A provider whose exchange throws an
     *  I/O failure is read as a typed outcome here, never thrown to the turn, which would report a local credential
     *  failure as the upstream resetting the connection (audit, Nov 9, 2026). The exchange is asked about [refused], the
     *  credential the refused send carried, so a second refusal of a token a first one already renewed adopts that
     *  renewal instead of spending the next refresh token (Nov 10, 2026). */
    private suspend fun exchange(
        ctx: PostContext,
        state: RetryState,
        failed: RetryOutcome.Failed?,
        known: RefreshOutcome? = null,
        refused: Credentials? = null,
    ): Exchange {
        if (known == null && !ctx.auth.allowRefreshAfterFailure(failed?.deadCredential == true)) return Exchange.REFUSED
        val perf = ctx.observers.perf
        val outcome = known ?: run {
            perf?.add(PerfKeys.REFRESHES, 1)
            TurnPerfTiming.timedOr(perf, PerfKeys.REFRESH_MS) {
                Cancellables.runCatchingCancellable { ctx.auth.exchange(refused) }
                    .getOrElse { RefreshOutcome.TransportFailed(it) }
            }
        }
        state.loginRefusal = (outcome as? RefreshOutcome.Rejected)?.refusal
        return when (outcome) {
            is RefreshOutcome.Refreshed -> Exchange.RENEWED.also { ctx.observers.authRefreshObserver() }
            is RefreshOutcome.Unavailable, is RefreshOutcome.TransportFailed -> Exchange.UNAVAILABLE
            RefreshOutcome.NoCredentialsFile, RefreshOutcome.NoRefreshToken, is RefreshOutcome.Rejected,
            is RefreshOutcome.ReadFailed, is RefreshOutcome.PersistFailed,
            -> Exchange.REFUSED
        }
    }

    /** The dialect's own repair of the body it built, once per turn: null when it has none for this answer, or the
     *  turn already spent its one amendment. */
    private fun amended(
        ctx: PostContext,
        failed: RetryOutcome.Failed,
        bodyJson: String,
        state: RetryState,
    ): LoopStep.Amend? {
        val status = failed.evidence.status.takeIf { state.ledger.count(Spend.AMEND) < MAX_AMENDS } ?: return null
        val amended = ctx.recovery.amendBodyOnFailure(status, failed.evidence.body.orEmpty(), bodyJson) ?: return null
        state.ledger.took(RetryStep.Again(0L, How.AMEND_REASONING), failed.cause)
        ctx.onRetry("amending request body after $status and retrying once")
        return LoopStep.Amend(amended)
    }

    /** One failure asked of the engine: the cause it was asked as, where the turn stood, and the answer it read,
     *  which a transport error and a torn stream have none of. */
    private data class Asked(val cause: FailureCause, val at: Position, val failed: RetryOutcome.Failed? = null)
}

/** A stream that ended before it carried an event the client saw: sent fresh, as section 8's table sends one. */
private val TORN_BEFORE_CLIENT = FailureCause.Path.Torn(Tear.NO_EVENTS, toolOpen = false)
