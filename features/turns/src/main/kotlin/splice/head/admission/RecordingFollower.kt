// NEW (2026-12-24): the wire of a compaction's retry while it follows a recording that is still being written. The
// drive it follows detached from its own client, so that turn's pinger has stopped, and its keepalives were never
// recorded: a retry following a silent upstream read no byte at all until the summary's next frame, and a client counts
// silence against its stall watchdog. The follower keeps its own client alive, at a turn's own heartbeat cadence
// (ClientPinger).
package splice.head.admission

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.head.wire.FrameRecording
import splice.head.wire.FrameWrite
import splice.head.wire.HEARTBEAT_EVERY_TICKS
import splice.head.wire.NATIVE_CLIENT_PING_MS
import splice.head.wire.PING_FRAME
import splice.http.SseFraming
import splice.upstream.Ticker

/** One retry's client, written through [write]; [ticker] paces its keepalives. */
internal class RecordingFollower(private val write: FrameWrite, private val ticker: Ticker) {
    /** The recorded frames and the keepalives come from two coroutines, and the client reads whole frames. */
    private val wire = Mutex()

    /** How many recorded frames the client was sent. */
    var frames: Int = 0
        private set

    /** Every frame recorded so far, then every one still arriving, with a keepalive wherever the recording is silent
     *  for a heartbeat's length. Answers whether the recording is a whole answer; a client that left fails it. */
    suspend fun follow(recording: FrameRecording): Boolean = coroutineScope {
        val keepalive = launch { keepAlive() }
        try {
            recording.follow { frame ->
                wire.withLock {
                    write(frame)
                    frames += 1
                }
            }
        } finally {
            keepalive.cancel()
        }
    }

    /** A ping event is what the client counts as progress, and it is legal only once the message started: before the
     *  recording's first frame the comment holds the connection. */
    private suspend fun keepAlive() {
        var seen = 0
        var silentTicks = 0
        while (true) {
            if (!ticker.awaitTick(NATIVE_CLIENT_PING_MS)) return
            wire.withLock {
                silentTicks = if (frames == seen) silentTicks + 1 else 0
                seen = frames
                if (silentTicks == HEARTBEAT_EVERY_TICKS) {
                    silentTicks = 0
                    write(if (frames == 0) SseFraming.PING_COMMENT else PING_FRAME)
                }
            }
        }
    }
}
