// NEW: per-turn RunnerSignals construction, split from TurnDriveFactory
// (concentration, 2026-08-19) so the factory is not billed for splice.head.round.
// Same-package.
package splice.head.turn

import splice.core.failure.ClientWire
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.util.LogSink
import splice.head.HeadHealthCounters
import splice.head.round.RunnerSignals
import splice.head.wire.ClientChannel
import splice.upstream.Provider
import splice.upstream.retry.TurnWatchdog
import splice.upstream.retry.WatchdogFired
import splice.upstream.transport.HeaderRedaction

private const val ROUND_FAILURE_SNIPPET = 160

internal class DriveSignals(
    private val provider: Provider,
    /** The ONE thing this collaborator needs from the head (V4-105 item 3). It took the whole
     *  [HeadDeps] to reach `deps.log`, which meant every change anywhere in that 25-parameter bundle
     *  reported this file as a caller — the coupling was to the bundle, not to the seam. */
    private val log: LogSink,
    private val health: HeadHealthCounters,
) {
    fun make(watchdog: TurnWatchdog, channel: ClientChannel, perf: TurnPerf): RunnerSignals =
        RunnerSignals(
            watchdogFired = { watchdog.fired != null },
            // A detached compaction's recording is its reader: its rounds carry on and its tears stay failures.
            clientGone = { channel.readerGone },
            onRoundFailure = { f ->
                // Absorbed round failures still count for the G20 health split (code-review 2026-07-24).
                val said = HeaderRedaction.redactText(f.evidence.message).take(ROUND_FAILURE_SNIPPET)
                log(
                    "[${provider.key}] mid-stream ${ClientWire.ownType(f.cause).wireName} absorbed by " +
                        "re-anchor: $said\n",
                )
                if (f.cause.providerReported) health.provider() else health.local()
            },
            onSearchRound = { perf.setCount(PerfKeys.SEARCH_ROUNDS, it.toLong()) },
            onReanchor = { fromScratch ->
                // V4-116 (5), THE EVIDENCE ROW. Two numbers, because neither is interpretable
                // alone: one POST after nine silent minutes and five POSTs after twenty seconds
                // each are opposite diagnoses, and only the pair tells them apart.
                //
                // The silence is read HERE rather than passed in, because this is the one place
                // that holds the watchdog — see ReanchorSpentHook for why the runner must not be
                // taught a fact it cannot see.
                perf.add(PerfKeys.REANCHORS, 1)
                // V4-444: and WHICH of the two it was. A person reading the row asks a different
                // question of an answer that resumed than of a round that started over, and the
                // runner is the one place that can tell them apart (ReanchorSpentHook).
                if (fromScratch) perf.add(PerfKeys.REANCHORS_FROM_SCRATCH, 1)
                // `as?` on purpose: a re-anchor that was NOT triggered by the watchdog (a tear
                // converted by SseRoundDriver.tearOutcome, or a provider-reported failure) has no
                // silence to report, and stamping 0 would claim a stall that never happened.
                (watchdog.fired as? WatchdogFired.Idle)?.let { perf.add(PerfKeys.STALL_MS, it.idleMs) }
            },
        )
}
