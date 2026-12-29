// NEW: v0.4.0 FEATURES.md §8 — a client that falls a full buffer behind on its notification
// stream loses the stale backlog, never the fact that its cached lists may have changed.
package splice.control.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val BUFFER = 256
private const val SERVER = "fs"

class McpSessionsTest {
    private val sessions = McpSessions(HostClock { 0L })

    private fun create(on: McpSessions, server: String, initialized: JsonObject, id: String? = null): McpSession =
        checkNotNull(on.create(server, initialized, id))

    @Test
    fun `a full stream collapses the backlog to the list invalidations plus the newest notification`() {
        val session = create(sessions, SERVER, buildJsonObject {})
        val newest = """{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}"""
        repeat(BUFFER + 1) { sessions.fanOut(SERVER, newest) }
        val drained = generateSequence { session.stream.tryReceive().getOrNull() }.toList()
        val invalidations = listOf("tools", "prompts", "resources").map {
            """{"jsonrpc":"2.0","method":"notifications/$it/list_changed"}"""
        }
        assertEquals(invalidations, drained)
    }

    // V4-148. Mutant: register the adopted session with put instead of putIfAbsent. A client that
    // retried its request while the first adoption was still handshaking gets two sessions under one
    // id, and the one the map forgets holds its child's notifications where nobody reads them.
    @Test
    fun `adopting one id twice keeps one session until its client ends it, and then none`() {
        val first = create(sessions, SERVER, buildJsonObject {}, "held-by-the-client")
        val second = create(sessions, SERVER, buildJsonObject {}, "held-by-the-client")

        assertSame(first, second)
        assertSame(first, sessions.get(SERVER, "held-by-the-client"))
        assertTrue(first.adopted, "minted under the client's own id")
        sessions.fanOut(SERVER, "once")
        assertEquals("once", first.stream.tryReceive().getOrNull())
        assertTrue(first.stream.tryReceive().isFailure, "one session, so one delivery")

        sessions.end(SERVER, "held-by-the-client")

        assertNull(sessions.create(SERVER, buildJsonObject {}, "held-by-the-client"), "a late adoption of an ended id")
        assertNull(sessions.get(SERVER, "held-by-the-client"))
    }

    @Test
    fun `eviction activity includes the time the last session ended`() {
        var now = 100L
        val timed = McpSessions(HostClock { now })
        val session = create(timed, SERVER, buildJsonObject {})
        now = 200L
        timed.end(SERVER, session.id)
        assertEquals(200L, timed.lastActivity(SERVER))
    }

    @Test
    fun `a server is busy for one idle window after its last session ends, then idle`() {
        val session = create(sessions, SERVER, buildJsonObject {})
        sessions.end(SERVER, session.id)
        assertTrue(sessions.busy(SERVER, now = 5_000L, idleMillis = 10_000L))
        assertTrue(!sessions.busy(SERVER, now = 10_000L, idleMillis = 10_000L))
        assertTrue(!sessions.busy("other", now = 0L, idleMillis = 10_000L), "another server never ended a session")
    }

    @Test
    fun `below the buffer nothing is dropped or reordered`() {
        val session = create(sessions, SERVER, buildJsonObject {})
        repeat(BUFFER) { sessions.fanOut(SERVER, "$it") }
        val drained = generateSequence { session.stream.tryReceive().getOrNull() }.toList()
        assertEquals((0 until BUFFER).map { "$it" }, drained)
        assertTrue(session.stream.tryReceive().isFailure)
    }
}
