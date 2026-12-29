// Websocket rounds over a real socket to a peer on 127.0.0.1: what the peer is sent, when the socket is let go, and what
// a close says of the round it ended.
package splice.dialect.responses.websocket

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import splice.core.util.ElapsedClock
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

private const val QUESTION = """{"role":"user","content":"start"}"""
private const val NEXT_QUESTION = """{"role":"user","content":"next"}"""
private const val CHAIN_TTL_MS = 1_000L

// Smaller than any request below, so every frame is over it.
private const val SMALL_FRAME_BYTES = 64L
private const val PEER_FAILURE = 1011

class LoopbackWsRoundTest {
    private val now = AtomicLong(0)
    private val clock = ElapsedClock(now::get)
    private val completes = { round: Int -> PeerReply(listOf(completed(round))) }

    @Test
    fun `an instruction prefix over the peer's frame limit is never sent and the round goes to HTTP`() {
        LoopbackRig(prefill = true, answer = completes).use { rig ->
            rig.runner.frameLimit.maxBytes = SMALL_FRAME_BYTES

            assertNull(runBlocking { rig.attempt(body(QUESTION)) }, "HTTP serves the round")

            assertTrue(rig.peer.requests.isEmpty(), "the peer would close on the frame: ${rig.peer.requests}")
            assertTrue(rig.logs.any { "prefill_frame_too_large" in it }, rig.logs.toString())
        }
    }

    @Test
    fun `a conversation back after its chain expired warms its instructions again`() {
        val session = ResponsesWsSession(ttlMs = CHAIN_TTL_MS, clock = clock)
        LoopbackRig(session, prefill = true, answer = completes).use { rig ->
            round(rig, body(QUESTION))
            now.addAndGet(CHAIN_TTL_MS * 2)
            round(rig, body(QUESTION, NEXT_QUESTION))

            val warmups = rig.peer.requests.map { it["generate"] == JsonPrimitive(false) }
            assertEquals(listOf(true, false, true, false), warmups, "each turn is a warm-up, then the turn itself")
        }
    }

    @Test
    fun `the sweep lets its schedule go with the last socket and the next round starts another`() {
        var sweep: Runnable? = null
        var scheduled = false
        LoopbackRig(clock = clock, answer = completes).use { rig ->
            rig.transport.sweeps = WsSweeps { _, task ->
                sweep = task
                scheduled = true
                AutoCloseable { scheduled = false }
            }
            for (sockets in 1..2) {
                round(rig, body(QUESTION))
                assertTrue(scheduled, "an open socket keeps the sweep going")
                checkNotNull(sweep).run()
                assertTrue(scheduled, "a socket idle under the limit stays open, so the sweep does too")

                now.addAndGet(SOCKET_IDLE_CLOSE_MS)
                checkNotNull(sweep).run()
                assertFalse(scheduled, "no socket is left, so nothing scheduled holds the transport")
                assertEquals(sockets, rig.peer.connections)
            }
        }
    }

    @Test
    fun `a close names the events before it by protocol word only`() {
        val answer = { _: Int ->
            val hostile = """{"type":"boom\n[ws] a line the peer wrote"}"""
            PeerReply(listOf("""{"type":"response.created"}""", hostile), close = PEER_FAILURE)
        }
        LoopbackRig(answer = answer).use { rig ->
            val torn = assertThrows<IOException> { round(rig, body(QUESTION)) }

            val said = generateSequence<Throwable>(torn) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
            assertTrue("after 2 events (response.created, ?)" in said, said)
            assertFalse("a line the peer wrote" in said + rig.logs, said + rig.logs)
        }
    }

    private fun round(rig: LoopbackRig, body: String) = runBlocking {
        checkNotNull(rig.attempt(body)) { "the round fell back to HTTP: ${rig.logs}" }.events.collect()
    }

    private fun completed(round: Int) =
        """{"type":"response.completed","response":{"id":"resp_$round","status":"completed","output":[]}}"""

    private fun body(vararg input: String) =
        """{"model":"gpt-6.1-sol","instructions":"guide","input":[${input.joinToString(",")}]}"""
}
