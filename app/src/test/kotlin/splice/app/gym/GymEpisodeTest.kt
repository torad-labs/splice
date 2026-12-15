package splice.app.gym

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.GymOutcome
import splice.core.turn.GymTransport
import splice.core.turn.ObservedUsage
import java.util.UUID

class GymEpisodeTest {
    @Test
    fun `a stalled writer drops a middle event and reserves a source-counted terminal`() = episode { stream ->
        val output = StringBuilder()
        val stalled = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val pump = async(start = CoroutineStart.UNDISPATCHED) {
            stream.pump {
                stalled.complete(Unit)
                resume.await()
                output.append(it.decodeToString())
            }
        }
        val turn = checkNotNull(stream.begin(request()))
        stalled.await()
        repeat(3) { turn.upstream(GymTransport.HTTP, 503, 1) }
        resume.complete(Unit)
        kotlinx.coroutines.yield()
        turn.completed(GymOutcome.ERROR, null)
        assertTrue(stream.close())
        pump.await()
        val rows = GymDecoder.read(output.toString())
        assertEquals(listOf("1", "2", "3", "5", "6"), rows.map { it.text("seq") })
        assertEquals("lost", rows.last().text("coverage"))
        assertEquals("3", rows.last().text("upstream_count"))
        assertEquals("1", rows.last().text("request_count"))
        assertEquals("1", rows.last().text("turn_count"))
    }

    @Test
    fun `revocation cancels a blocked write and erases queued facts including a seal`() = episode { stream ->
        val output = StringBuilder()
        val turn = checkNotNull(stream.begin(request()))
        turn.completed(GymOutcome.OK, ObservedUsage(4, 2, 0, 0))
        stream.close()
        val resume = CompletableDeferred<Unit>()
        val pump = async(start = CoroutineStart.UNDISPATCHED) {
            stream.pump {
                resume.await()
                output.append(it.decodeToString())
            }
        }
        val ack = async(start = CoroutineStart.UNDISPATCHED) { stream.revoke()?.await() }
        ack.await()
        val atAck = output.toString()
        resume.complete(Unit)
        turn.upstream(GymTransport.HTTP, 200, 0)
        pump.await()
        assertEquals(atAck, output.toString())
        assertEquals("", atAck)
    }

    @Test
    fun `revoke waits through the final stream flush even with no queued rows`() = episode { stream ->
        val flushing = CompletableDeferred<Unit>()
        val flushed = CompletableDeferred<Unit>()
        val output = StringBuilder()
        val sink = object : GymWrite {
            override suspend fun invoke(line: ByteArray) {
                output.append(line.decodeToString())
            }

            override suspend fun finish() {
                flushing.complete(Unit)
                withContext(NonCancellable) { flushed.await() }
            }
        }
        val pump = async(start = CoroutineStart.UNDISPATCHED) { stream.pump(sink) }
        val ack = async(start = CoroutineStart.UNDISPATCHED) { stream.revoke()?.await() }
        flushing.await()
        assertFalse(ack.isCompleted)
        flushed.complete(Unit)
        ack.await()
        pump.await()
        assertTrue(output.isEmpty())
    }

    @Test
    fun `revoking a reserved subscription waits for empty framing before acknowledgement`() = episode { stream ->
        checkNotNull(stream.begin(request())).completed(GymOutcome.OK, null)
        stream.close()
        val ack = async(start = CoroutineStart.UNDISPATCHED) { stream.revoke()?.await() }
        assertFalse(ack.isCompleted)
        val output = StringBuilder()
        val sink = object : GymWrite {
            override suspend fun invoke(line: ByteArray) {
                output.append(line.decodeToString())
            }

            override suspend fun finish() {
                assertFalse(ack.isCompleted)
                output.append("EOF")
            }
        }
        stream.pump(sink)
        ack.await()
        assertEquals("EOF", output.toString())
    }

    @Test
    fun `a failed response before body startup releases revocation and forbids late framing`() = episode { stream ->
        val ack = async(start = CoroutineStart.UNDISPATCHED) { stream.revoke()?.await() }
        stream.responseEnded()
        ack.await()
        val sink = object : GymWrite {
            override suspend fun invoke(line: ByteArray): Unit = error("late data")

            override suspend fun finish(): Unit = error("late framing")
        }
        stream.pump(sink)
        assertNull(stream.begin(request()))
    }

    @Test
    fun `trusted close fences admission but receives the pending bill exactly once`() = episode { stream ->
        val output = StringBuilder()
        val turn = checkNotNull(stream.begin(request()))
        val close = async(start = CoroutineStart.UNDISPATCHED) { stream.close() }
        assertFalse(close.isCompleted)
        assertNull(stream.begin(request()))
        turn.completed(GymOutcome.EMPTY, null)
        assertTrue(close.await())
        turn.completed(GymOutcome.OK, ObservedUsage(4, 2, 0, 0))
        turn.upstream(GymTransport.WS, null, 2)
        assertFalse(stream.close())
        stream.pump { output.append(it.decodeToString()) }
        val rows = GymDecoder.read(output.toString())
        assertEquals(listOf("request", "turn_complete", "terminal"), rows.map { it.text("kind") })
        assertEquals("empty", rows[1].text("outcome"))
        assertEquals("complete", rows.last().text("coverage"))
    }

    @Test
    fun `close interrupts pending work and late evidence cannot change its terminal`() = episode { stream ->
        val turn = checkNotNull(stream.begin(request()))
        assertTrue(stream.close())
        turn.upstream(GymTransport.HTTP, 200, 2)
        turn.completed(GymOutcome.OK, ObservedUsage(3, 4, 1, 0))
        val output = StringBuilder()
        stream.pump { output.append(it.decodeToString()) }
        val rows = GymDecoder.read(output.toString())
        assertEquals(listOf("request", "terminal"), rows.map { it.text("kind") })
        assertEquals("interrupted", rows.last().text("coverage"))
        assertEquals("0", rows.last().text("turn_count"))
    }

    private fun request() = GymRequest(UUID.randomUUID().toString(), 1, 1)

    private fun episode(block: suspend kotlinx.coroutines.CoroutineScope.(GymEpisode) -> Unit) = runTest {
        val process = ProcessBuilder("sleep", "60").start()
        try {
            val launcher = checkNotNull(GymLauncher.Capture.of(process.pid()))
            val stream = GymStream(request().id, request().id, request().id)
            val episode = GymEpisode(stream, launcher, 2, null)
            checkNotNull(episode.subscribe())
            assertNull(episode.subscribe())
            withTimeout(10_000) { block(episode) }
        } finally {
            process.destroyForcibly().waitFor()
        }
    }
}
