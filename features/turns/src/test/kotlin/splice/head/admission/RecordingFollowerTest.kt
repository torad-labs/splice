// NEW: a retry that follows a compaction still running reads keepalives through the upstream's silences, at the cadence
// an ordinary turn's client reads them. The recording holds none: the drive's own pinger stops when its client leaves.
package splice.head.admission

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.head.wire.FrameRecording
import splice.head.wire.FrameWrite
import splice.head.wire.HEARTBEAT_EVERY_TICKS
import splice.upstream.Ticker

private const val START = "event: message_start\ndata: {}\n\n"
private const val DELTA = "event: content_block_delta\ndata: {}\n\n"
private const val PING = "event: ping\ndata: {\"type\":\"ping\"}\n\n"
private const val COMMENT = ": ping\n\n"

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingFollowerTest {
    private val ticks = Channel<Unit>(Channel.UNLIMITED)
    private val read = mutableListOf<String>()
    private val recording = FrameRecording()
    private val follower = RecordingFollower(
        FrameWrite { frame -> read += frame },
        Ticker {
            ticks.receive()
            true
        },
    )

    @Test
    fun `a retry following a silent compaction is pinged until the answer goes on`() = runTest {
        recording.append(START)
        val followed = async { follower.follow(recording) }
        runCurrent()
        // The first tick still sees the frame just sent; the silence counts from there.
        silence(1 + HEARTBEAT_EVERY_TICKS)
        assertEquals(listOf(START, PING), read)
        silence(HEARTBEAT_EVERY_TICKS)
        assertEquals(listOf(START, PING, PING), read)

        recording.append(DELTA)
        recording.complete(whole = true)

        assertTrue(followed.await(), "the recording's own verdict is the follower's")
        assertEquals(listOf(START, PING, PING, DELTA), read)
        assertEquals(2, follower.frames, "a keepalive is no frame of the recording")
    }

    @Test
    fun `before the message started the retry's connection is held by a comment`() = runTest {
        val followed = async { follower.follow(recording) }
        runCurrent()
        silence(HEARTBEAT_EVERY_TICKS)
        assertEquals(listOf(COMMENT), read, "no event may come before message_start")

        recording.complete(whole = false)
        assertEquals(false, followed.await())
    }

    private suspend fun TestScope.silence(count: Int) {
        repeat(count) { ticks.send(Unit) }
        runCurrent()
    }
}
