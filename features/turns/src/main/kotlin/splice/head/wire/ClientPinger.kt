// The client-liveness pinger split out of ClientChannel: an SSE COMMENT every interval while no
// downstream writes flow, plus the real `ping` heartbeat every HEARTBEAT_EVERY_TICKS ticks.
package splice.head.wire

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import splice.core.util.Cancellables
import splice.http.SseFraming
import splice.upstream.Ticker

/** One channel's client-liveness pinger: a dead client is detected by a failed keepalive write,
 *  which flips clientGone and cancels or detaches the turn. */
internal class ClientPinger(private val channel: ClientChannel) {
    fun launch(
        scope: CoroutineScope,
        turnJob: Job,
        ticker: Ticker,
        lost: LostClient,
        heartbeat: Heartbeat = Heartbeat {},
    ): Job =
        scope.launch {
            val pingMs = lost.pingMs
            val heartbeatEvery = (HEARTBEAT_EVERY_TICKS * NATIVE_CLIENT_PING_MS + pingMs - 1) / pingMs
            var seenFrames = channel.socketFrames.get()
            var silentTicks = 0
            while (isActive) {
                // HD-19: the ping cadence is a named Ticker, not a bare delay. ProcessTicker always
                // returns true, so this loop is exactly as unbounded as before; a test can wire a
                // ticker that paces N pings instantly and then stops the loop.
                if (!ticker.awaitTick(pingMs)) return@launch
                if (channel.detached.get()) {
                    // A frame write detached the channel before this tick: the one log line for it.
                    val note = "client gone (${channel.who(lost.session)}a frame write failed); $DETACHED_NOTE"
                    lost.log("[${lost.headKey}] $note\n")
                    return@launch
                }
                val frames = channel.socketFrames.get()
                if (frames != seenFrames) {
                    seenFrames = frames
                    silentTicks = 0
                } else {
                    silentTicks += 1
                }
                // A dead client fails the keepalive in the same two shapes as the frame write; the
                // heartbeat rides timedClientWrite, so its failure surfaces here too.
                // runCatchingCleanup rethrows cancellation by contract, so a cancelled pinger is
                // never misread as a dead client.
                val pingFailure = Cancellables.runCatchingCleanup {
                    if (silentTicks >= heartbeatEvery) {
                        // Outside writeMutex: the heartbeat is an emitter frame and takes the lock
                        // itself on the way through timedClientWrite (a non-reentrant Mutex).
                        silentTicks = 0
                        heartbeat()
                        // The heartbeat is itself a socket frame: consume it, or the next tick
                        // reads it as client traffic and the cadence drifts to 16 ticks.
                        seenFrames = channel.socketFrames.get()
                    } else {
                        channel.writeMutex.withLock {
                            val started = channel.delivery.elapsedMs()
                            channel.writer.write(SseFraming.PING_COMMENT)
                            channel.delivery.keepalive(SseFraming.PING_COMMENT, started)
                        }
                    }
                }.exceptionOrNull()
                if (pingFailure != null) {
                    channel.clientLost(turnJob, lost, CLIENT_CHANNEL_KEEPALIVE_FAILURE)
                    return@launch
                }
            }
        }
}
