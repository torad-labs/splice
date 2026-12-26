// V4-456: the paced release loop split out of ClientChannel so the channel owns only the write
// surface while this loop releases held deltas on the head's ticker.
package splice.head.wire

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import splice.core.perf.PerfKeys
import splice.core.util.Cancellables
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.upstream.Ticker

/** The paced release loop of one streaming turn: wakes when the pacer first holds a frame, then
 *  releases what is due once a tick until nothing waits. */
internal class DeltaPacerLoop(private val channel: ClientChannel) {
    var job: Job? = null
        private set

    /** Launched beside the pinger for a streaming turn only; a channel with no loop never holds a
     *  frame, so every other caller writes exactly as before. */
    fun launch(
        scope: CoroutineScope,
        turnJob: Job,
        ticker: Ticker,
        clock: ElapsedClock,
        lost: LostClient,
    ): Job {
        channel.pacer.active = true
        return scope.launch {
            try {
                while (channel.pacer.active) {
                    channel.pacer.awaitSignal()
                    if (!releaseUntilEmpty(turnJob, ticker, clock, lost)) return@launch
                }
            } finally {
                channel.pacer.active = false
            }
        }.also { job = it }
    }

    /** One wake's work: a release each tick until nothing waits. False when the loop has to stop — the
     *  ticker ended, or a release found the client gone (handled here, like a failed keepalive). */
    private suspend fun releaseUntilEmpty(
        turnJob: Job,
        ticker: Ticker,
        clock: ElapsedClock,
        lost: LostClient,
    ): Boolean {
        do {
            val waitedFrom = clock()
            if (!ticker.awaitTick(PACE_TICK_MS)) return false
            val late = (clock() - waitedFrom - PACE_TICK_MS).coerceAtLeast(0)
            val release = Cancellables.runCatchingCleanup { releaseDue(clock, late) }
            if (release.isFailure) {
                channel.clientLost(turnJob, lost, CLIENT_CHANNEL_PACED_FAILURE)
                return false
            }
        } while (release.getOrThrow())
        return true
    }

    /** Writes this tick's due frames under writeMutex; true while frames still wait. [lateMs] is how far the tick
     *  ran past its schedule, charged to each turn it released frames for: a daemon starved of CPU delays
     *  every tick, a provider burst does not. */
    private suspend fun releaseDue(clock: ElapsedClock, lateMs: Long): Boolean = channel.writeMutex.withLock {
        channel.pacer.due(clock()).forEach {
            channel.socketWrite(it.frame, it.perf, clock, it.modelOutput, it.facts)
            it.perf.maxCount(PerfKeys.OUT_TICK_LATE_MAX_MS, lateMs)
        }
        channel.pacer.stillHeld()
    }

    /** The turn's last frame is written: let the loop release what it holds, at its pace (bounded by the
     *  pacing window), then stop it — at once when nothing is held, so an ordinary turn's response closes
     *  without waiting a tick. Whatever a loop that ended early left behind goes out now, in order; a
     *  failure here is the lost client the turn's own writes already reported, so it is discarded. */
    suspend fun finish(pacing: Job?, clock: ElapsedClock) {
        if (pacing == null) return
        channel.pacer.finish()
        if (channel.writeMutex.withLock { channel.pacer.stillHeld() }) pacing.join() else pacing.cancel()
        HandledFailures.recordResult(
            Cancellables.runCatchingCleanup {
                channel.writeMutex.withLock {
                    channel.pacer.takeAll(clock()).forEach {
                        channel.socketWrite(it.frame, it.perf, clock, it.modelOutput, it.facts)
                    }
                }
            },
            "client_channel.finish_pacing",
        )
        if (job === pacing) job = null
    }
}
