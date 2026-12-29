// A poll of the session mod that has been picked for a message answers with it, however long splice takes to record the
// handoff: one that timed out meanwhile left the message `handed` with nobody to enter it. No message is given out
// twice: once its handoff is recorded, the same ID is only ever answered with what became of it.
package splice.desktop.steer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DesktopSteerClaimTest {
    @TempDir
    lateinit var tmp: Path

    private val recording = CountDownLatch(1)
    private val release = CountDownLatch(1)

    @Test
    fun `a poll picked for a message waits for it past its own time limit`() = runBlocking {
        val steer = stalledSteer()
        withTimeout(WAIT_MS) {
            val poll = async(Dispatchers.IO) { steer.takeNext("cli-1", timeoutMs = 200L) }
            while (!steer.isListening("cli-1")) yield()
            val sent = async(Dispatchers.IO) { steer.submitPeer("cli-1", "mail-1", "Please look") }
            assertTrue(recording.await(WAIT_MS, TimeUnit.MILLISECONDS))
            withTimeoutOrNull(1_000L) { poll.join() }
            release.countDown()
            assertTrue(sent.await() is SteerSubmission.Handed)
            assertEquals("mail-1", poll.await()?.id)
        }
    }

    @Test
    fun `the same message sent twice at once is given to one poll only`() = runBlocking {
        val steer = stalledSteer()
        withTimeout(WAIT_MS) {
            val first = async(Dispatchers.IO) { steer.takeNext("cli-1", timeoutMs = 60_000L) }
            while (!steer.isListening("cli-1")) yield()
            val sent = async(Dispatchers.IO) { steer.submitPeer("cli-1", "mail-1", "Please look") }
            assertTrue(recording.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val second = async(Dispatchers.IO) { steer.takeNext("cli-1", timeoutMs = 60_000L) }
            while (!steer.isListening("cli-1")) yield()
            assertTrue(steer.submitPeer("cli-1", "mail-1", "Please look") is SteerSubmission.Handed)
            release.countDown()
            assertEquals(SteerSubmission.Duplicate("mail-1", "cli-1", SteerDelivery.HANDED), sent.await())
            assertEquals(listOf(null, "mail-1"), listOf(first.await()?.id, second.await()?.id))
        }
    }

    @Test
    fun `a message handed over late is never given out again while handed or unknown`() = runBlocking {
        val steer = stalledSteer()
        withTimeout(WAIT_MS) {
            val poll = async(Dispatchers.IO) { steer.takeNext("cli-1", timeoutMs = 200L) }
            while (!steer.isListening("cli-1")) yield()
            val sent = async(Dispatchers.IO) { steer.submitPeer("cli-1", "mail-1", "Please look") }
            assertTrue(recording.await(WAIT_MS, TimeUnit.MILLISECONDS))
            withTimeoutOrNull(1_000L) { poll.join() }
            release.countDown()
            assertTrue(sent.await() is SteerSubmission.Handed)
            for (state in listOf(SteerDelivery.HANDED, SteerDelivery.UNKNOWN)) {
                if (state == SteerDelivery.UNKNOWN) assertTrue(steer.recordReceipt("mail-1", state))
                val next = async(Dispatchers.IO) { steer.takeNext("cli-1", timeoutMs = 500L) }
                while (!steer.isListening("cli-1")) yield()
                val again = steer.submitPeer("cli-1", "mail-1", "Please look")
                assertEquals(SteerSubmission.Duplicate("mail-1", "cli-1", state), again)
                assertNull(next.await(), "nothing is given out for a message already $state")
            }
        }
    }

    @Test
    fun `a poll picked for a message that could not be recorded is let go`() = runBlocking {
        val inTheWay = Files.writeString(tmp.resolve("a-file"), "")
        val steer = DesktopSteer(
            inTheWay.resolve("desktop-steer.json"),
            SignedSteerVerifier(emptyList()),
            waitForModMs = 0L,
        )
        withTimeout(WAIT_MS) {
            val poll = async(Dispatchers.IO) { steer.takeNext("cli-1", timeoutMs = 60_000L) }
            while (!steer.isListening("cli-1")) yield()
            assertThrows<IOException> { runBlocking { steer.submitPeer("cli-1", "mail-1", "Please look") } }
            assertNull(poll.await())
        }
    }

    /** A mailbox that stalls as it records its first handoff, from [recording] until [release]. The clock is read by
     *  the poll, then for the duplicate check, the pick and the record: that fourth read is the one held. */
    private fun stalledSteer(): DesktopSteer {
        val reads = AtomicInteger()
        return DesktopSteer(
            tmp.resolve("desktop-steer.json"),
            SignedSteerVerifier(emptyList()),
            clock = {
                if (reads.incrementAndGet() == RECORD_READ) {
                    recording.countDown()
                    check(release.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the record was never let through" }
                }
                1_000L
            },
            waitForModMs = 0L,
        )
    }
}

private const val RECORD_READ = 4
private const val WAIT_MS = 10_000L
