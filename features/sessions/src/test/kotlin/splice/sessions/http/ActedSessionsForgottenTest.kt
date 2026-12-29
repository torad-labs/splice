// NEW: Dec 29, 2026 — a daemon runs for weeks and people write to session after session. What a message leaves behind
// for the session it went to is dropped once enough other sessions were written to: memory does not grow with every
// session there ever was. Seen from outside: the id a request brought in can be collected.
package splice.sessions.http

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.session.SessionPane
import splice.core.session.SessionPanes
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.TerminalSource
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.UUID

/** How many sessions are written to, one message each. */
private const val WRITTEN_TO = 600

/** Garbage collections given to a dropped id before it counts as held. */
private const val COLLECTIONS = 20

class ActedSessionsForgottenTest {
    /** Every session's pane, watching the very id each request brought in without holding it. */
    private class WatchingPanes : SessionPanes {
        private val asked = mutableListOf<WeakReference<String>>()

        override fun paneFor(sessionId: String): SessionPane {
            asked += WeakReference(sessionId)
            return SessionPane("%7")
        }

        override fun remember(sessionId: String, pane: SessionPane) = Unit

        override fun forget(sessionId: String) = Unit

        /** The ids still in memory, one for each request that brought one. */
        fun held(): Int {
            val ids = IdentityHashMap<String, Unit>()
            asked.mapNotNull { it.get() }.forEach { ids[it] = Unit }
            return ids.size
        }
    }

    @Test
    fun `sessions written to long ago are not kept in memory for as long as the daemon runs`() = testApplication {
        val panes = WatchingPanes()
        val terminal = FakeTerminal()
        val drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) })
        application {
            routing {
                post("/api/sessions/{id}/say") {
                    drive.sayJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
                }
            }
        }

        repeat(WRITTEN_TO) {
            val said = client.post("/api/sessions/${UUID.randomUUID()}/say") { setBody("""{"text": "go on"}""") }
            assertEquals(HttpStatusCode.OK, said.status)
        }

        assertEquals(WRITTEN_TO, terminal.sent.size, "every message was typed")
        val held = generateSequence {
            System.gc()
            panes.held()
        }.take(COLLECTIONS).firstOrNull { it <= WRITTEN_TO / 2 } ?: panes.held()
        assertTrue(held <= WRITTEN_TO / 2, "$held of the $WRITTEN_TO sessions written to are still in memory")
        Reference.reachabilityFence(drive)
    }
}
