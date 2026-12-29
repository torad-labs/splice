// NEW: V4-148 — a session id this host does not know is adopted, not answered with the spec's
// "session not found". Claude Code does not reinitialize on that signal: its tools stop working for
// the rest of the session while /mcp still shows the server connected, and only a relaunch recovers
// (claude-code #60949, #55970, #59442, #55228). These cells are the three things adoption must settle:
// a restart is invisible, an ended session stays ended, and an overflowed one still reinitializes.
package splice.control.mcp

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class McpSessionAdoptionTest : McpHostFixture() {
    // Mutant: answer the lookup miss with 404 again. The client that outlived the daemon loses every
    // tool for the rest of its session, with /mcp still showing the server connected.
    @Test
    fun `a session that outlived the host keeps working under the id the client already holds`() = runBlocking {
        boot()
        val session = init()
        assertTrue(text(call(session, 1, "echo", "before")).contains("echo=before"))
        val childBefore = text(call(session, 2, "echo")).substringBefore(" echo=")

        host.stop()
        boot()

        assertTrue(text(call(session, 3, "echo", "after")).contains("echo=after"), "the same id still serves")
        assertNotEquals(
            childBefore,
            text(call(session, 4, "echo")).substringBefore(" echo="),
            "a new child answers it: the adoption is real, not a surviving process",
        )
    }

    // Mutant: drop the overflow tombstone in expire(). The sweep forgets the overflowed session, the
    // next request adopts its id, and the client keeps caching lists whose invalidations were dropped.
    @Test
    fun `an overflowed session reinitializes, before and after the sweep forgets it`() = runBlocking {
        boot()
        val session = init()
        call(session, 8, "overflow")
        assertEquals(404, host.post("fake", session, MCP_HOST_LIST).status)

        clock.now += 1
        host.sweep()

        assertEquals(404, host.post("fake", session, MCP_HOST_LIST).status, "an overflow is not adoptable")
    }

    // Mutant: keep the strict version check for adopted sessions. The 404 this row removes is traded
    // for a 400 on the client's very next request, and the client is just as broken.
    @Test
    fun `an adopted session speaks the version the client negotiated before the restart`() = runBlocking {
        boot()
        val session = init()
        host.stop()
        boot()

        val reply = host.post("fake", session, MCP_HOST_LIST, protocolVersion = "2025-06-18")

        assertEquals(200, reply.status, reply.body)
        assertTrue(host.protocolAccepted("fake", session, "2025-06-18"))
        awaitLogged("adopted the client's session")
        assertEquals(200, host.post("fake", session, MCP_HOST_LIST, protocolVersion = "2025-06-18").status)
        val said = synchronized(log) { log.toString() }
        assertEquals(
            1,
            said.split("negotiated 2025-11-25 where the client still names").size - 1,
            "the version difference is logged once, where the session is adopted",
        )
    }
}
