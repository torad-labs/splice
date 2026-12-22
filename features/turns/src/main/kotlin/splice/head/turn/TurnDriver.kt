// NEW: split from HeadServer (2026-07-18, the audit's god-file finding — done properly instead
// of suppressed): everything PER-TURN lives here. HeadServer owns the server shell + admission;
// this file owns the drive: SSE channel wiring → upstream POST → watchdog + client-liveness
// pinger → translator → honesty pipeline → sole terminal → telemetry.
//
// HD-24 (concentration campaign): this class held twelve types and imported nine subsystems in one
// file. Twenty members moved out into three packages — splice.head.round (the round runners,
// which already had zero dependence on TurnDrive/TurnDriver), sibling files in
// splice.head (failure classification, honest-ending, per-turn context assembly), and
// splice.head.wire (the client write surface, which that package already owns the rest of).
// TurnDriver keeps exactly what HeadServer needs: open the right response shape, drive one turn to
// an honest end, hold health counters. See TurnDrive.kt, TurnDriveFactory.kt, TurnFailures.kt,
// TurnEnding.kt, CancellationSeal.kt, TurnFinish.kt, TurnTelemetry.kt, SseRoundDriver.kt,
// TearAwareEvents.kt, DrivePorts.kt in this package; RoundPorts.kt, RoundValues.kt, RoundSplice.kt,
// RoundStrategy.kt, FoldRunner.kt, FoldRounds.kt, ReanchorRunner.kt, ReanchorContinuation.kt in
// splice.head.round; ClientChannel.kt, TurnWiring.kt in splice.head.wire.
package splice.head.turn

import io.ktor.server.application.ApplicationCall
import splice.core.failure.HeadVoice
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.turn.TurnMeta
import splice.head.HeadDeps
import splice.head.HeadHealthCounters
import splice.head.HeadHealthCounts
import splice.head.admission.LocalRefusal
import splice.head.admission.LocalResponses
import splice.head.compact.CompactionReplay
import splice.head.hold.HeadOwnLogin
import splice.head.transport.CredentialHolds
import splice.head.transport.SseRoundConsume
import splice.head.transport.SseRoundDriver
import splice.head.transport.SseRoundPost
import splice.head.transport.TearAwareEvents
import splice.head.transport.WsRoundDriver
import splice.head.transport.ZeroEventFailure
import splice.head.usage.ServedTurnReport
import splice.head.usage.TurnSpend
import splice.head.usage.TurnStreamAnswers
import splice.head.wire.DetachOwner
import splice.head.wire.TurnWiring
import splice.upstream.Provider
import splice.upstream.RetryNotice

/** Drives one streamed turn end-to-end. Owned by HeadServer; one instance per head. */
internal class TurnDriver(
    private val provider: Provider,
    private val deps: HeadDeps,
    /** NO DEFAULT (V4-105): the driver does not own this, it SHARES it — the same instance is what
     *  makes a replay visible to the server that will serve it, and a defaulted `CompactionReplay()`
     *  let a caller get a private empty one that compiled, ran, and silently could not replay
     *  anything. A value that must be shared is exactly the parameter a default must not supply, so
     *  the compiler now asks every construction site for it. */
    private val compactionReplay: CompactionReplay,
    /** The head's voice (failure-handling slice 2), which HeadServer builds once: admission takes each turn's voice
     *  from it, and the answers served without an upstream turn speak in it. */
    internal val voice: HeadVoice,
) {
    private val log get() = deps.log

    /** What this route prices its own turns at, whatever books it counts them into. */
    private val price = TurnPrice(provider.catalog)

    private val telemetry =
        TurnTelemetry(
            provider.key,
            deps.stores.perfStats,
            deps.log,
            deps.seams.clock,
            TurnSpend(
                deps.stores.economicsStore,
                deps.quotaBundle.budget,
                deps.stores.perfStats.retired,
                price,
            ),
            deps.seams.events,
            ServedTurnReport(deps.seams.reports.served, price),
        )
    private val health = HeadHealthCounters()
    private val failures = TurnFailures(provider)
    private val zeroEvent = ZeroEventFailure(provider, log)
    private val driveFactory = TurnDriveFactory(provider, deps, health)
    private val sseRoundDriver = SseRoundDriver(
        WsRoundDriver(
            provider,
            log,
            ZeroEventClassifier { drive, outcome, bodyText, eventsBase ->
                zeroEvent.classify(
                    drive,
                    outcome,
                    bodyText,
                    drive.perfCounter(PerfKeys.EVENTS_IN) - eventsBase,
                    telemetry,
                )
            },
            answerObserver = TurnStreamAnswers(deps.stores.usageStore),
            clock = splice.core.util.WallClock(System::currentTimeMillis),
            holds = CredentialHolds { headers, carrier -> deps.traffic.upstream.credentialCooldown(headers, carrier) },
        ),
        SseRoundPost(
            provider,
            deps.traffic.upstream,
            deps.stores.usageStore,
            deps.turnQuota,
            SseRoundConsume(provider, zeroEvent, telemetry, TearAwareEvents(provider, deps.log)),
            RetryNotice { log("[${provider.key}] $it\n") },
        ),
        provider.upstreamUrl,
    )
    private val ending = TurnEnding(
        log,
        telemetry,
        health,
        TurnConnEnd(provider, log, telemetry, failures, health),
        TurnKnownEnd(provider, log, telemetry, health),
    )
    private val usageStamp = TurnUsageStamp(deps.stores.usageStore)
    private val cancellationSeal = CancellationSeal(provider, log, telemetry, health, usageStamp)
    private val turnFinish = TurnFinish(
        deps.seams.clock,
        log,
        usageStamp,
        health,
        telemetry,
    )
    private val oneDrive = TurnOneDrive(
        provider,
        deps,
        TurnRoundRun(
            provider,
            log,
            sseRoundDriver,
            turnFinish,
            deps.stores.captures.wireTap,
            usageStamp,
            deps.traffic.upstream,
        ),
    )

    /** V4-99 item 5: the seal contract the two drive entries actually need, held here so they
     *  no longer take the whole driver to reach one function. */
    // `internal`, not `private`: a test that builds a TurnStreamer to exercise the detached
    // stop order needs the contract the entry now takes, and it cannot reach the four
    // collaborators this is assembled from (V4-99 item 5).
    internal val sealedDrive = SealedDrive(
        failures,
        oneDrive,
        ending,
        cancellationSeal,
        HeadOwnLogin(provider.auth, deps.traffic.upstream.ownLogin),
    )
    private val streamer = TurnStreamer(provider, deps, driveFactory, sealedDrive, compactionReplay)

    /** The detachment seams both transport shapes share; built once, handed down whole. */
    private val detachOwner =
        DetachOwner(log, compactionReplay, streamer.detachScope, streamer.detachContext, streamer.detachTurns)

    /** What a compaction retry is served from without an upstream turn (CompactionReplay): a streamed replay, a
     *  collect hold, or a streamed recording collected for a stream:false fallback. HeadAdmission calls it. */
    internal val localResponses = LocalResponses(provider, deps, compactionReplay, voice)

    // Pre-priced HD-24 contingency: collect() moved to its own file (CollectTurn.kt) because the
    // un-split TurnDriver.kt measured ratio 1.83, just over the 1.8 gate.
    private val collectTurn = CollectTurn(
        provider,
        driveFactory,
        sealedDrive,
        deps.turnQuota,
        detachOwner,
        deps.traffic.upstream.retryWall,
        TurnWiring(replies = deps.stores.clientWindows.replies),
    )

    /** G20: passive health snapshot for HeadServer.healthSnapshot() — the control-plane's
     *  /api/heads aggregation, never the per-head /health liveness route (external contract). */
    internal fun healthCounters(): HeadHealthCounts = health.snapshot()

    internal fun rateLimitSnapshot(): splice.core.head.RateLimitHealth = health.rateLimitSnapshot()

    /** Open the SSE writer, wire the per-turn collaborators, run the single turn. */
    suspend fun stream(call: ApplicationCall, inputs: TurnInputs): Boolean =
        streamer.stream(call, inputs)

    /** A request the proxy answers itself with no upstream turn: Claude Code's activity side query (ActivityLabel),
     *  or a team server's notice. */
    suspend fun answerLocally(call: ApplicationCall, local: Preparation.Local, perf: TurnPerf) {
        localResponses.answer(call, local, perf)
        val model = provider.catalog.stripSuffixes(local.model)
        telemetry.localAnswers.localAnswer(local.sessionId, model, perf, activity = local.activity)
    }

    /** Drive one turn, emit classified failures, and — if a cancellation lands (head stop,
     *  write-timeout, parent cancel) — seal the terminal honestly before rethrowing (see
     *  [CancellationSeal]). ONE copy, shared by [stream] and [collect], so the sealing contract
     *  cannot drift between them.
     *
     *  [seal] gates the cancellation seal to the STREAM path only: [collect] passes seal=false —
     *  it never commits a 200 before its terminal respondText, so a cancelled collect has no
     *  half-open response to rescue; sealing there only wrote an error body nobody reads while
     *  polluting localOriginErrors (review 2026-07-22 round 3).
     *
     *  catchingTurnFailure rethrows CancellationException (caught HERE, after sealing);
     *  runCatchingCancellable (splice.core.util) doesn't fit — its catch list is I/O +
     *  (de)serialization for local best-effort work, not the turn-transport failure classes
     *  [TurnEnding.emitFailure] dispatches on.
     *
     *  `internal`, not `private` (named widening, HD-24): [CollectTurn] calls this too, so the L3
     *  seal contract stays the one copy stream and collect both share, across the file split. */

    /** Non-stream sibling of [stream]: Claude Code sends stream:false on some internal calls (the
     *  Node predecessor served them by collecting the terminal object). See [CollectTurn]. */
    suspend fun collect(call: ApplicationCall, inputs: TurnInputs): Boolean =
        collectTurn.collect(call, inputs)

    /** V4-99 item 4: ONE entry for every locally-refused turn (no account selectable, or the
     *  admission rate limit). Local admission, not an upstream failure, so it must not colour
     *  upstream health — and it must be VISIBLE: see TurnTelemetry.recordLocalRefusal. */
    fun recordLocalRefusal(meta: TurnMeta, perf: TurnPerf, t0: Long, refusal: LocalRefusal) {
        health.local()
        if (refusal.tag == splice.core.perf.OutcomeTag.RATE_LIMITED.wire) health.cooldownHeld()
        telemetry.recordLocalRefusal(meta, perf, t0, refusal)
    }

    /** A request splice turned away at the gate, before its body was read (V4-444): a row of its own and the local
     *  health count, with no model, since none was chosen. */
    fun recordGateRefusal(tag: splice.core.perf.OutcomeTag, session: String?) {
        health.local()
        telemetry.localAnswers.gateRefusal(tag, session)
    }

    /** Head restart = fresh diagnostic baseline (the HeadHealth doc's promised behavior; the
     *  counters lived through control-plane restarts before — review 2026-07-19). The counters only: the logins' holds
     *  are HeadLifecycle.restart's to clear, and a head's first start keeps them. */
    internal fun resetHealth() {
        health.reset()
    }

    /** Cancel active turns with a head-owned cause while their client sockets are still open. */
    internal fun stopActive() = oneDrive.stopActive()

    /** #523: a retiring head's cut, which keeps the turns already answering ([TurnOneDrive.retireActive]). A
     *  compaction or a collect turn whose client is gone has no stream left to finish for, so it ends here with the
     *  rest of what is cut, and the retry its client sends reaches the next daemon. #525: one that is answering a
     *  client still connected is kept like any other turn; until Nov 12, 2026 every one of them ended here. */
    internal fun retireActive(): Int = (oneDrive.retireActive() - streamer.retireDetached()).coerceAtLeast(0)

    /** Waits, at most [withinMs], for the calls the kept turns left at work ([TurnOneDrive.finishCalls]). */
    internal suspend fun finishCalls(withinMs: Long): Unit = oneDrive.finishCalls(withinMs)

    /** A restarted head reuses this driver. */
    internal fun headStarted() = oneDrive.headStarted()

    /** Head stop: end the detached compactions this head still drives; the scope stays usable for
     *  the restart (TurnStreamer.stopDetached). */
    internal fun stopDetached() = streamer.stopDetached()

    /** Head stop, once the provider has stopped its rounds: rows still waiting on a source round are written with
     *  what is known (TurnTelemetry.flushHeld). */
    internal fun flushHeldRows() = telemetry.flushHeld()
}
