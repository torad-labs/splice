// PORT-OF: splice/gateway/head/TurnDriver.kt (assembleDrive) @ 86f1411 — invariants unchanged: the
// construction site of the per-turn drive — perf stamping, TurnWatchdog, RunnerSignals,
// TurnPipeline, output clamp. Split out (HD-24) so it can take [deps] whole (dropping
// splice.core.util and splice.head.usage from TurnDriver, whose last named references left with
// it) instead of the loose ElapsedClock/LogSink getters TurnDriver used to forward. [health] is a
// separate constructor param, not read off HeadDeps: it is the SAME HeadHealthCounters instance
// TurnDriver owns across every turn (cumulative counting), not a per-turn dependency.
package splice.head.turn

import splice.core.auth.ClientAuthProvider
import splice.core.perf.PerfKeys
import splice.core.turn.WatchdogBudget
import splice.core.util.JsonWire
import splice.head.HeadDeps
import splice.head.HeadHealthCounters
import splice.head.admission.KeyNaming
import splice.head.hold.ClientWallHeader
import splice.head.hold.HeldTurn
import splice.head.hold.TurnWaitsAtHead
import splice.head.hold.resources.HoldSurfaces
import splice.head.hold.resources.SessionWall
import splice.head.hold.resources.TurnHold
import splice.head.transport.TurnAccountHandoff
import splice.head.wire.ClientChannel
import splice.head.wire.TurnTerminal
import splice.upstream.Provider
import splice.upstream.TurnRetry
import splice.upstream.retry.NON_STREAM_HOLD_MS
import splice.upstream.retry.RetryLedger
import splice.upstream.retry.TurnWatchdog
import splice.upstream.transport.RemainingTurnWait
import kotlin.time.Duration.Companion.milliseconds

internal class TurnDriveFactory(
    private val provider: Provider,
    private val deps: HeadDeps,
    private val health: HeadHealthCounters,
) {
    private val driveSignals = DriveSignals(provider, deps.log, health)
    private val drivePipeline = DrivePipeline(provider, deps)
    private val heldFallback = HeldModelFallback(deps.quotaBundle, provider.catalog, deps.log, deps.traffic.held)

    /** What a row records as its account when no login is proved for the turn. A key head names the key that
     *  sent the request, and a key head with no key names nothing: "primary" is left for a head holding a login
     *  splice cannot name, so a row never reads as a bare word while a key sat behind it, and never invents one
     *  where no key is there at all. */
    private fun accountLabel(naming: KeyNaming): String? = when (naming) {
        is KeyNaming.Named -> naming.label
        KeyNaming.Missing -> null
        KeyNaming.None -> if (provider.auth is ClientAuthProvider) "claude-code" else "primary"
    }

    /** A hold must fit the client's estimated recovery timer. That estimate cannot time out generation:
     *  Claude Code 2.1.348 accepted a streamed summary at 666 s, while a similar request was cut mid-text
     *  at 570 s by the estimate. The actual session wall and progress watchdog still limit generation. */
    private fun holdWall(inputs: TurnInputs, session: SessionWall, stream: Boolean): SessionWall {
        val clock = deps.seams.clock
        return when {
            !stream -> SessionWall(clock, minOf(session.capAtMs(), inputs.t0 + NON_STREAM_HOLD_MS), marginMs = 0L)
            inputs.built.meta.compact -> {
                val timer = ClientWallHeader.compactionTimerMs(JsonWire.byteSize(inputs.built.requestBody))
                SessionWall(clock, inputs.t0 + minOf(inputs.clientWallMs, timer))
            }
            else -> session
        }
    }

    /** The watchdog budget [inputs]'s turn runs under. A compact turn's silence before its first output is bounded by
     *  totalCap only — see WatchdogBudget.forCompact for the live evidence; normal turns keep the provider budget. A
     *  turn through the team server's door also carries the server's `stream_idle_seconds` as its deadline (#791). */
    private fun budget(inputs: TurnInputs): WatchdogBudget {
        val live = deps.traffic.watchdog?.invoke() ?: provider.watchdog
        val provided = if (inputs.built.meta.compact) live.forCompact() else live
        val deadline = inputs.slot.pace.streamDeadlineMs ?: return provided
        return provided.copy(streamDeadline = deadline.milliseconds)
    }

    /** Assemble the per-turn drive around a terminal (SseEmitter for stream, CollectingTerminal for
     *  collect) and its channel — everything else (watchdog, pipeline, headers) is shape-neutral. */
    fun assembleDrive(
        inputs: TurnInputs,
        emitter: TurnTerminal,
        channel: ClientChannel,
        stream: Boolean = true,
    ): TurnDrive {
        val built = inputs.built
        val perf = inputs.perf
        val meta = built.meta
        // The actual serialized round supplies wire size at TurnRoundRun's post boundary.
        // Tool-surface partition sizes — the expected-delta instrument (#959): setCount (not add)
        // so a request that stamped tools_deferred=0 is VISIBLE, never silently absent.
        meta.tools.eager?.let { perf.setCount(PerfKeys.TOOLS_EAGER, it.toLong()) }
        meta.tools.deferred?.let { perf.setCount(PerfKeys.TOOLS_DEFERRED, it.toLong()) }
        // Paced on the head's watchdog ticker, so the wall and the cap fall on the head's own clock.
        val watchdog = TurnWatchdog(
            budget(inputs),
            deps.seams.clock,
            deps.seams.watchdogTicker,
            log = { deps.log("[${provider.key}] $it") },
        )
        val wall = SessionWall(deps.seams.clock, inputs.t0 + inputs.clientWallMs)
        watchdog.wallAt(wall.capAtMs())
        val holdWall = holdWall(inputs, wall, stream)
        // Retry admission shares the watchdog's renewal, rather than a second elapsed-time cap.
        // The origin remains after admission and preparation, never the time spent queued.
        val remainingTurnWait = RemainingTurnWait(watchdog::remainingMs)
        val signals = driveSignals.make(watchdog, channel, perf)
        val retry = retryWiring(inputs, emitter, watchdog, channel, holdWall)
        val wiring = TurnDriveWiring(
            accountHandoff = deps.quotaBundle.activePool?.let { pool ->
                TurnAccountHandoff(pool, deps.turnQuota, heldFallback, deps.traffic.held)
            },
            route = provider.route(meta),
            retry = retry.retry,
            holdServed = retry.holdServed,
            loginLeft = retry.loginLeft,
            sourceRoundStarted = retry.sourceRoundStarted,
        )
        return TurnDrive(
            inputs = inputs,
            emitter = emitter,
            watchdog = watchdog,
            pipeline = drivePipeline.make(meta),
            signals = signals,
            channel = channel,
            remainingTurnWait = remainingTurnWait,
            wiring = wiring,
        ).also { drive ->
            drive.accountLabel.fallback = accountLabel(inputs.accountQuota.keyNaming)
            drive.accountLabel.names = deps.quotaBundle.credentialAccountNames
        }
    }

    /** What the turn's retry ledger, hold-served and login-left notices and source-round hook are, built together. */
    private data class RetryWiring(
        val retry: TurnRetry,
        val holdServed: Runnable,
        val loginLeft: Runnable,
        val sourceRoundStarted: TurnDrive.SourceRoundStarted,
    )

    /** A turn's retained wait owns its slot, watchdog, wire and request memory together. */
    private fun retryWiring(
        inputs: TurnInputs,
        emitter: TurnTerminal,
        watchdog: TurnWatchdog,
        channel: ClientChannel,
        holdWall: SessionWall,
    ): RetryWiring {
        val built = inputs.built
        val waiter = deps.traffic.upstream.retryWaiter
        val holds = deps.traffic.liveTurns.holds
        val held = HeldTurn(holds, waiter, deps.traffic.upstream.retryWall)
            .also { turn -> inputs.slot.held.onRelease { holds.leave(turn) } }
        val hold = TurnHold(
            held,
            HoldSurfaces(
                emitter,
                inputs.slot.held,
                watchdog,
                deps.traffic.liveTurns,
                channel.lost,
                inputs.heapLease,
            ),
            holdWall,
            deps.traffic.upstream.retryWall,
        ) { built.requestBody.toString().length.toLong() }
        val ledger = RetryLedger(holds)
        return RetryWiring(
            retry = TurnRetry(ledger, TurnWaitsAtHead(waiter, emitter, hold, inputs.noHold)),
            holdServed = Runnable {
                holds.served(ledger.login)
                ledger.served()
            },
            loginLeft = Runnable { holds.leave(held) },
            sourceRoundStarted = TurnDrive.SourceRoundStarted { job ->
                deps.traffic.liveTurns.driving(inputs.slot.held, job)
            },
        )
    }
}
