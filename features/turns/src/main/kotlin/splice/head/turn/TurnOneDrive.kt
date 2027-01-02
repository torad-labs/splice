// NEW: the per-turn job/pinger/totalCap envelope around RoundStrategy.
// Split from TurnDriver (concentration, 2026-08-19) so neither file is
// billed for the other's subsystems. Same-package.
package splice.head.turn

import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.core.turn.HeadStopSignal
import splice.head.HeadDeps
import splice.head.usage.RoundSpend
import splice.head.usage.ServedTurnReport
import splice.head.wire.Heartbeat
import splice.head.wire.LostClient
import splice.upstream.Provider
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker
import splice.upstream.transport.UpstreamEnding

internal class TurnOneDrive(
    private val provider: Provider,
    private val deps: HeadDeps,
    private val roundRun: TurnRoundRun,
    /** V4-456: the frame tick paced output is released on (ClientChannel.launchPacer). Not
     *  [HeadDeps.HeadSeams.ticker]: that is the client pinger's two-second liveness cadence, and a test
     *  that feeds the pinger its ticks one at a time must not have the pacer consume them — a paced tail
     *  waiting on a tick nobody sends holds the turn's admission slot after message_stop. */
    private val paceTicker: Ticker = ProcessTicker(),
) {
    private val lifecycle = Any()
    private var stopSignal = HeadStopSignal()
    private val activeJobs = mutableMapOf<Job, TurnDrive>()

    /** The head's capabilities (docs/specs/harness.md), run before a turn's first round. */
    private val harness = HarnessStep(
        provider,
        deps.seams.session.harness,
        deps.seams.session.sessionProject,
        deps.traffic.liveTurns,
        deps.traffic.upstream.retryWall,
        RoundSpend(ServedTurnReport(deps.seams.reports.served, TurnPrice(provider.catalog)), deps.quotaBundle.budget),
    )

    /** Stop unfinished child turns before the engine closes their client sockets. */
    fun stopActive() {
        // A turn held on a capability stops waiting and goes upstream as today, so it is kept, not cut: the head's
        // seal wait lets it finish (docs/specs/harness.md, decision 6).
        val held = harness.stop()
        val jobs = synchronized(lifecycle) {
            stopSignal.stop()
            activeJobs.filterValues { it.slot !in held }.keys.toList()
        }
        jobs.forEach { it.cancel(HeadRestart()) }
    }

    /** #523: the cut a retiring head makes, and how many turns it kept. A turn whose upstream has begun answering is
     *  kept to its end, because Claude Code does not send again a turn cut after its answer began: the session stops
     *  until someone types into it. A held turn is kept too: pre-turn waits end, and admitted model calls finish.
     *  Every other turn is cut as [stopActive] cuts it: its client has
     *  read nothing but pings, so it sends the turn again and the next daemon answers. */
    fun retireActive(): Int {
        val held = harness.retire()
        val (kept, cut) = synchronized(lifecycle) {
            // #525 (2026-11-12): retired, not stopping, so a kept code-mode round is not told to stop.
            stopSignal.retire()
            activeJobs.entries.map { it.key to it.value }.partition { (_, drive) ->
                drive.perf.hasMark(PerfKeys.FIRST_BYTE) || drive.slot in held
            }
        }
        cut.forEach { (job, _) -> job.cancel(HeadRestart()) }
        return kept.size
    }

    /** At the deadline, cut even held turns before stopping their tools. A normal stop releases a hold into another
     *  model round, which there is no time for here. Otherwise the remaining budget belongs to calls beside the
     *  client's, whose results the next daemon will read. */
    suspend fun finishCalls(withinMs: Long) {
        if (withinMs <= 0) {
            val expired = synchronized(lifecycle) { activeJobs.keys.toList() }
            expired.forEach { it.cancel(HeadRestart.Deadline()) }
        }
        harness.finish(withinMs)
    }

    /** The same driver is used after a head restart; new turns may run again. */
    fun headStarted() {
        harness.started()
        synchronized(lifecycle) {
            if (stopSignal.refusesNewTurns) stopSignal = HeadStopSignal()
        }
    }

    // The turn coroutine is a CHILD job: the watchdog cancels just the turn subtree (then the
    // blocking Writer still lets the honest error frame out), while a client disconnect cancels
    // the PARENT call and propagates DOWN into the turn — a parentless Job() severed that, so
    // Esc'd turns kept streaming upstream and pinning gate slots until the watchdog cap
    // (the audit's top concurrency finding, 2026-07-18).

    /** Null when the turn ran to its own terminal; otherwise the ending its last round had, for the caller to write
     *  once the pinger, the pacer and the cap poller below have stopped (the order an exception took before). */
    suspend fun driveOneTurn(drive: TurnDrive, pingClient: Boolean = true): UpstreamEnding? {
        // CompletableJob completed in finally: a plain child Job never completes on its own and
        // would park the PARENT call forever after the turn returns.
        val owner = synchronized(lifecycle) { stopSignal }
        val turnJob = newTurnJob(owner, drive)
        // V4-319: the operator's stop cancels exactly this job, the one the watchdog cancels (LiveTurns).
        deps.traffic.liveTurns.driving(drive.slot, turnJob)
        // Per TURN: the line counts the heartbeats of the current quiet stretch to thin its lines out,
        // and the turn's voice says it (failure-handling slice 2).
        val progress = TurnProgressLine(drive.inputs.voice)
        return try {
            withContext(turnJob + owner) {
                val self = this
                // Whole-turn client-liveness pinger (2026-07-19 storm): launched BEFORE the first
                // upstream attempt so the headers-wait (minutes on a long prefill) and the retry
                // backoffs are covered too — the per-attempt scope only started it after upstream
                // headers, so a client that hung up mid-retry left a zombie turn pinning its gate
                // slot and re-hammering the rate-limited account for a listener that was gone.
                // OFF for the non-stream collect path: there is no open SSE channel to ping (the
                // whole body is buffered and sent once), so liveness can't be probed mid-turn.
                val pinger = if (pingClient) {
                    drive.channel.launchClientPinger(
                        self,
                        turnJob,
                        deps.seams.ticker,
                        LostClient(provider.key, deps.log, drive.sessionTag(), drive.inputs.slot.pace.pingMs),
                        // The pinger's two frames (ClientChannel.HEARTBEAT_EVERY_TICKS): the ping
                        // that re-arms the client's stall watchdog, and — unless the operator turned
                        // it off — the status line that makes the wait visible instead of blank.
                        heartbeat = Heartbeat {
                            drive.emitter.heartbeat()
                            if (deps.policy.progressLine()) {
                                // Composed only if the emitter actually writes it: a line built for
                                // a dropped write spends the intro and the clock reading with it.
                                drive.emitter.progress { fresh ->
                                    progress.next(
                                        elapsedMs = deps.seams.clock() - drive.t0,
                                        sawOutput = drive.perf.hasMark(PerfKeys.FIRST_DELTA),
                                        fresh = fresh,
                                    )
                                }
                            }
                        },
                    )
                } else {
                    null
                }
                // NF-03: whole-turn totalCap poller, unconditional (non-stream turns burn wall
                // clock too). launchIn keeps the idle tiers stream-scoped; this one only samples
                // elapsed, so connect/backoff/refresh/between-rounds time finally counts.
                // V4-456: streaming only, like the pinger — the collect path has no wire to pace.
                val pacing = if (pingClient) launchPacing(drive, self, turnJob) else null
                val capPoller = drive.watchdog.launchTotalCap(self, turnJob)
                try {
                    // The response is open and pinged while the turn's capabilities work; a refusal ends it here.
                    harness.before(drive, holdable = pingClient)?.let { return@withContext it }
                    roundRun.run(drive, self, turnJob).also {
                        pacing?.let { drive.channel.finishPacing(it, deps.seams.clock) }
                    }
                } finally {
                    pacing?.cancel()
                    pinger?.cancel()
                    capPoller.cancel()
                }
            }
        } finally {
            synchronized(lifecycle) { activeJobs.remove(turnJob) }
            turnJob.complete()
        }
    }

    private suspend fun newTurnJob(owner: HeadStopSignal, drive: TurnDrive): CompletableJob {
        val job = Job(currentCoroutineContext()[Job])
        val cut = synchronized(lifecycle) {
            activeJobs[job] = drive
            owner.refusesNewTurns
        }
        if (cut) job.cancel(HeadRestart())
        return job
    }

    /** V4-456: a provider batch (a whole thinking summary in one read) reaches the client spread over the
     *  pacing window instead of in one frame. driveOneTurn waits for the paced tail before it returns
     *  (ClientChannel.finishPacing), so the response never closes on a held frame. */
    private fun launchPacing(drive: TurnDrive, scope: CoroutineScope, turnJob: Job): Job =
        drive.channel.launchPacer(
            scope,
            turnJob,
            paceTicker,
            deps.seams.clock,
            LostClient(provider.key, deps.log, drive.sessionTag()),
        )
}
