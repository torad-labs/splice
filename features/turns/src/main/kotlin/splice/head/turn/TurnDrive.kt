// PORT-OF: splice/gateway/head/TurnDriver.kt (TurnDrive) @ 86f1411 — invariants
// unchanged: the per-turn collaborators + data the drive needs. Split out (HD-24) because
// TurnDrive is already a package-wide type (WsRoundDriver + DrivePorts read it) — a package-wide
// type should not live inside one consumer. TurnInputs lives in TurnInputs.kt.
package splice.head.turn

import kotlinx.serialization.json.JsonObject
import splice.core.perf.PerfKeys
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.perf.TurnPerf
import splice.core.server.TurnLimit
import splice.core.server.TurnSpeed
import splice.core.turn.TurnMeta
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.turn.noRequestUsage
import splice.core.weights.ServedWeights
import splice.head.perf.PerfHeld
import splice.head.perf.SourceRowHold
import splice.head.pipeline.TurnPipeline
import splice.head.round.HarnessOverProvider
import splice.head.round.ProvidedRounds
import splice.head.round.RoundUsage
import splice.head.round.RunnerSignals
import splice.head.round.ToolSurfaceRounds
import splice.head.surface.ToolErrorContinuation
import splice.head.transport.EmptyReasoningRun
import splice.head.transport.TurnAccountHandoff
import splice.head.transport.TurnAccountLabel
import splice.head.usage.QuotaTracker
import splice.head.wire.ClientChannel
import splice.head.wire.TurnTerminal
import splice.head.wire.TurnTrace
import splice.upstream.BuiltTurn
import splice.upstream.RoundInterceptor
import splice.upstream.ToolSearchPolicy
import splice.upstream.TurnRetry
import splice.upstream.VendorRoute
import splice.upstream.credentials.AccountSelection
import splice.upstream.retry.InflightGate
import splice.upstream.retry.TurnWatchdog
import splice.upstream.transport.RemainingTurnWait
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The per-turn collaborators + data the drive needs, grouped so the drive signature stays one
 *  cohesive argument (they are all created together per request inside the SSE writer). */
internal data class TurnDrive(
    /** The admission-time inputs this drive was assembled from: the built request (typed, and THE wire — the
     *  round loop serializes `built.requestBody` per round and reasoning-continuation folding extends its `input`
     *  and re-POSTs without re-parsing; DR-168: a pre-serialized String twin used to sit beside it, and
     *  dispatch never read it), the admission slot, the clock origin, the perf and trace of this turn. */
    val inputs: TurnInputs,
    val emitter: TurnTerminal,
    val watchdog: TurnWatchdog,
    val pipeline: TurnPipeline,
    /** Runner liveness gates + the health hook for absorbed round failures (built once in
     *  TurnDriveFactory.assembleDrive; one construction site, the policies never drift). */
    val signals: RunnerSignals,
    /** The client-facing SSE channel: coalesced writer + write mutex + clientGone flag. */
    val channel: ClientChannel,
    val remainingTurnWait: RemainingTurnWait = RemainingTurnWait { Long.MAX_VALUE },
    /** Construction-time wiring: the provider route, account handoff and retry ledger the turn posts with. */
    val wiring: TurnDriveWiring = TurnDriveWiring(),
) {
    /** One drive owns the evolving request, login and accounting claims. Copying its construction inputs
     *  starts a new turn; an account handoff publishes the selected login and quota together. */
    private class Progress(inputs: TurnInputs) {
        @Volatile var selection = inputs.accountQuota

        @Volatile var body: JsonObject? = null

        @Volatile var held = PerfHeld()

        @Volatile var rounds: RoundInterceptor? = null

        /** The provider's own wrapper for the request the turn sends now. */
        val provided = ProvidedRounds(inputs.built.roundInterceptor)

        /** What the request the turn sends now says of itself: the built turn's, until the harness places another. */
        @Volatile var meta: TurnMeta = inputs.built.meta

        @Volatile var speed: TurnSpeed? = null

        @Volatile var endedBy: TurnLimit? = null

        @Volatile var served: ServedWeights = ServedWeights.Unknown

        @Volatile var turnId: String? = inputs.trace?.turnId
            private set

        @Synchronized
        fun sentTurnId(perf: TurnPerf): String = turnId ?: UUID.randomUUID().toString().also { id ->
            turnId = id
            perf.observations?.let { it.update(it.scope, it.links.copy(turnId = id)) }
        }

        private val rawRoundUsage = AtomicReference<RoundUsage?>(null)
        private val usageStampClaim = AtomicBoolean(false)
        private val accountBoundaryClaim = AtomicBoolean(false)

        /** Records exactly the usage a raw post returned: an intercepted one before code mode can use it
         *  to assemble another hidden round, and the rounds of a turn that ended before its finish.
         *  Input/cache are cumulative snapshots; output/reasoning accrue. The CAS loop is what makes two
         *  rounds landing at once merge rather than clobber. */
        fun mergeRawRound(outcome: TurnOutcome) {
            val usage = rawUsageOf(outcome)
            while (true) {
                val previous = rawRoundUsage.get()
                if (rawRoundUsage.compareAndSet(previous, (previous ?: RoundUsage()).plusRound(usage))) return
            }
        }

        private fun rawUsageOf(outcome: TurnOutcome): Usage = when (outcome) {
            is TurnOutcome.Success -> outcome.usage
            is TurnOutcome.Failure ->
                (outcome.partial?.usage ?: noRequestUsage) + outcome.salvagedUsage
            is TurnOutcome.ClientAbandoned -> outcome.salvagedUsage
        }

        /** The completed-round prefix available when a later raw post never returned an outcome. */
        fun rawUsage(): Usage? = rawRoundUsage.get()?.toUsage()

        /** Finish and every earlier ending share this per-turn claim: a known prefix is stamped once. */
        fun claimUsageStamp(): Boolean = usageStampClaim.compareAndSet(false, true)

        /** True once on the first round after an account switch. */
        fun claimAccountBoundary(): Boolean = accountBoundaryClaim.compareAndSet(false, true)
    }

    private val progress = Progress(inputs)

    /** The turn sends [turn]'s request in place of the built one, from its first round on, through the wrapper the
     *  provider made for that request. */
    internal fun place(turn: BuiltTurn) {
        progress.body = turn.requestBody
        progress.provided.current = turn.roundInterceptor
        progress.meta = turn.meta
    }

    /** The request the harness sends next was built as [turn]: its rounds pass through the wrapper the provider made
     *  for it. */
    internal fun sendingNext(turn: BuiltTurn) {
        progress.provided.current = turn.roundInterceptor
        progress.meta = turn.meta
    }

    /** The turn's rounds pass through [rounds], which answers the model's calls of a capability (docs/specs/harness.md,
     *  decision 12): set once, before the first round. Where the provider wraps its own rounds too (Codex code mode),
     *  the harness's run outside them. */
    internal fun answering(rounds: RoundInterceptor) {
        progress.rounds = HarnessOverProvider(rounds, progress.provided)
    }

    /** What the turn's capabilities did, for its perf row (docs/specs/harness.md, decision 10). */
    internal val held: PerfHeld get() = progress.held

    internal fun recordHeld(value: PerfHeld) {
        progress.held = value
    }

    fun interface SourceRoundStarted {
        fun started(job: kotlinx.coroutines.Job)
    }

    /** The upstream request, typed: the wire itself, serialized per round by the round strategy. */
    val requestBody: JsonObject get() = progress.body ?: inputs.built.requestBody
    val meta: TurnMeta get() = progress.meta
    val slot: InflightGate.Slot get() = inputs.slot.held
    val t0: Long get() = inputs.t0

    /** V4-174: the turn's trace when the head's is on; null records nothing. */
    val trace: TurnTrace? get() = inputs.trace
    val perf: TurnPerf get() = inputs.perf

    /** Per-turn upstream headers from BuiltTurn (e.g. grok conv-id affinity). */
    val turnHeaders: Map<String, String> get() = inputs.built.extraHeaders

    /** The provider's answering policy for THIS turn's deferred tool surface. Null = no deferral
     *  this turn, or the feature is off — the round loop is byte-for-byte unchanged. */
    val toolSearch: ToolSearchPolicy? get() = inputs.built.toolSearch

    /** Optional gateway-local wrapper around each posted round. */
    val roundInterceptor: RoundInterceptor? get() = progress.rounds ?: progress.provided.current

    /** Current login. Only a pre-accept native refusal can replace it within this turn. */
    val account: AccountSelection? get() = progress.selection.account
    val quota: QuotaTracker? get() = progress.selection.quota

    internal fun adopt(account: AccountSelection, quota: QuotaTracker?) {
        progress.selection = inputs.accountQuota.copy(account = account, quota = quota)
        // A turn that moved is no longer held on the login it left, so that login's other held turns can probe it.
        wiring.loginLeft?.run()
    }

    /** Trace ownership when captured; otherwise minted only when this drive actually posts to a tap. */
    val turnId: String? get() = progress.turnId

    fun sentTurnId(): String = progress.sentTurnId(perf)

    val collectPerf = CollectPerf()

    /** This turn's run of empty reasoning, across its rounds, read by both transports' round drivers. */
    val emptyReasoning = EmptyReasoningRun()

    val toolRounds = inputs.surface?.let { ToolSurfaceRounds(it, ToolErrorContinuation(inputs), channel.statusGate) }

    /** This turn's row, held while a source round it posted still streams ([splice.upstream.PostingTurnRow]). */
    val sourceRow = SourceRowHold()
    val sourceRoundStarted: SourceRoundStarted? get() = wiring.sourceRoundStarted

    /** Told when the provider accepts one of this turn.s requests: the turns held on the same login go on (failure-handling
     *  slice 5). */
    val holdServed: Runnable? get() = wiring.holdServed
    val accountHandoff: TurnAccountHandoff? get() = wiring.accountHandoff

    /** Where the provider routes this turn.s requests ([splice.upstream.Provider.route]), and told how each
     *  request and the turn itself ended. */
    val route: VendorRoute? get() = wiring.route

    /** How fast the model server read and wrote this turn, from its own `timings`, once a round finished with them;
     *  the server ledger carries it (server mode, F5). */
    val speed: TurnSpeed? get() = progress.speed

    internal fun recordSpeed(speed: TurnSpeed) {
        progress.speed = speed
    }

    /** The limit that ended the turn between two of its rounds (docs/specs/harness.md, decision 15); null while none
     *  has. No round follows one: a mode's `on_stop` hook is not asked about a turn a limit ended. */
    internal val endedBy: TurnLimit? get() = progress.endedBy

    internal fun recordEndedBy(limit: TurnLimit) {
        progress.endedBy = limit
    }

    /** The weights the turn's latest answer reported. */
    internal val served: ServedWeights get() = progress.served

    internal fun recordServed(served: ServedWeights) {
        progress.served = served
    }

    /** The turn.s one retry ledger and its waits (failure-handling slice 4): handed to every post of the turn,
     *  so a budget one spends is spent for all. Null for a drive built without one, whose posts each keep
     *  their own. */
    val retry: TurnRetry? get() = wiring.retry

    /** The account this turn's row names: observed per attempt, else the chosen login, else the head's label. */
    val accountLabel = TurnAccountLabel()

    /** Keep exact request evidence on the same account identity as this turn's legacy row. */
    internal fun observeAccount(key: String?) {
        accountLabel.observe(key, meta.scope.sessionId)
        val request = perf.observations ?: return
        val accountId = accountLabel.of(account?.account?.label)
        if (request.links.accountId != accountId) {
            request.update(request.scope, request.links.copy(accountId = accountId))
        }
    }

    /** The model the upstream is asked for: the meta's, read rather than copied. */
    val upstreamModel: String get() = meta.route.upstreamModel

    /** Stamps, before the row is written, whether the ending about to be recorded can be retried. */
    internal fun markPermanent(permanent: Boolean) =
        perf.setCount(PerfKeys.FAILURE_PERMANENT, if (permanent) 1L else 0L)

    /** Records exactly the usage a raw post returned: an intercepted one before code mode can use it to
     *  assemble another hidden round, and the rounds of a turn that ended before its finish.
     *  Input/cache are cumulative snapshots; output/reasoning accrue. */
    internal fun recordRawRound(outcome: TurnOutcome) {
        progress.mergeRawRound(outcome)
    }

    /** The completed-round prefix available when a later raw post never returned an outcome. */
    internal fun rawRoundUsage(): Usage? = progress.rawUsage()

    /** Finish and every earlier ending share this per-turn claim, so a known prefix cannot be stamped twice. */
    internal fun claimUsageStamp(): Boolean = progress.claimUsageStamp()

    /** True once on the first round after an account switch. */
    internal fun claimAccountBoundary(): Boolean = progress.claimAccountBoundary()

    /** The client session's short tag for log lines and perf rows; null when it sent none. */
    internal fun sessionTag(): String? = meta.scope.sessionId?.take(SESSION_TAG_CHARS)
}

/** Construction-time hooks for one turn's drive: what the factory resolves before the first round. */
internal data class TurnDriveWiring(
    val accountHandoff: TurnAccountHandoff? = null,
    val route: VendorRoute? = null,
    val retry: TurnRetry? = null,
    val holdServed: Runnable? = null,
    /** Takes the turn off the held turns of the login it was on, as it moves to another. */
    val loginLeft: Runnable? = null,
    val sourceRoundStarted: TurnDrive.SourceRoundStarted? = null,
)
