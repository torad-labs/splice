package splice.control.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** Calls a client gave up on, on a server that never answers them, and answers of any size. */
class McpAbandonedCallsTest : McpHostFixture() {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `any number of cancelled calls leaves the server answering and free to stop when idle`() = runBlocking {
        boot()
        val session = init()
        repeat(WRITE_QUEUE_CAPACITY + 1) { id ->
            val waiting = unanswered(session, id)
            val cancel = """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$id}}"""
            assertEquals(202, host.post("fake", session, cancel).status)
            val ended = withTimeout(MCP_HOST_STREAM_WAIT_MS) { waiting.await() }
            assertTrue(ended.toString().contains("the client cancelled this request"), "$ended")
        }
        assertTrue(text(call(session, 1_000, "echo", "after")).endsWith("echo=after"))
        assertStopsWhenIdle()
    }

    @Test
    fun `a call that timed out does not keep its server running`() = runBlocking {
        boot(requestTimeout = 300.milliseconds)
        val ended = unanswered(init(), 1).await()
        assertTrue(ended.toString().contains("did not answer in time"), "$ended")
        assertStopsWhenIdle()
    }

    @Test
    fun `a session that ends with a call open does not keep its server running`() = runBlocking {
        boot()
        val session = init()
        val waiting = unanswered(session, 1)
        assertTrue(host.endSession("fake", session))
        val ended = withTimeout(MCP_HOST_STREAM_WAIT_MS) { waiting.await() }
        assertTrue(ended.toString().contains("session ended"), "$ended")
        assertStopsWhenIdle()
    }

    @Test
    fun `a call refused because too many are open says it was not sent`() = runBlocking {
        boot()
        val session = init()
        val open = (1..WRITE_QUEUE_CAPACITY).map { id -> unanswered(session, id) }
        val refused = call(session, 1_000, "echo", "x").toString()
        assertTrue(refused.contains("this one was not sent"), refused)
        open.forEach { it.cancelAndJoin() }
    }

    @Test
    fun `an answer of two million characters arrives and its server goes on`() = runBlocking {
        boot()
        val session = init()
        val large = text(call(session, 1, "large"))
        assertEquals(2_097_152, large.substringAfter("echo=").length)
        val next = text(call(session, 2, "echo", "next"))
        assertEquals("${large.substringBefore(" ")} echo=next", next, "the same process answers both")
    }

    /** A call the child has read and will never answer. */
    private fun CoroutineScope.unanswered(session: String, id: Int): Deferred<JsonObject> {
        val read = dir.resolve("read-$id")
        return async(Dispatchers.IO) { call(session, id, "unanswered", read.toString()) }.also { awaitFile(read) }
    }

    private fun assertStopsWhenIdle() {
        clock.now += 31.minutes.inWholeMilliseconds
        host.sweep()
        assertFalse(hosted("fake"), "calls nobody waits for kept the server running")
    }
}
