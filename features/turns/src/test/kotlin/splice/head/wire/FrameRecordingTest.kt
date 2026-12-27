// NEW (2026-09-05): a detached compaction's frame record — followable while it is still being written.
package splice.head.wire

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FrameRecordingTest {
    /** The drive's verdict reaches a follower that was already on the recording when the drive
     *  ended: it is what LocalResponses.replay seals on (review of PR 137). */
    @Test
    fun `a follower gets the drive's verdict back - false when the recording is not a whole answer`() = runBlocking {
        val failed = FrameRecording()
        failed.append("event: message_start\n\n")
        val drained = CompletableDeferred<Unit>()
        val follower = async(Dispatchers.Default) {
            withTimeout(10_000) { failed.follow { drained.complete(Unit) } }
        }
        drained.await()
        failed.complete(whole = false)
        assertFalse(follower.await(), "an abandoned drive leaves no whole answer")

        val whole = FrameRecording()
        whole.append("event: message_stop\n\n")
        whole.complete(whole = true)
        assertTrue(whole.follow { }, "a clean terminal is a whole answer")
    }
}
