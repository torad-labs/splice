// NEW: Dec 29, 2026 (docs/peers.md, "Send as the peer" and "Message a session on another machine"): a send to a session
// on another machine keeps what a local one does. Its pin is met where the target runs, and an id whose message may
// have arrived goes again only to a receiver that keeps ids. Both machines here are the daemon's own routes.
package splice.sessions.peercontrol

import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionRecord
import java.nio.file.Path

class RemoteSendPinTest {
    private val cut = SendOutcome.Failed("the socket closed part way")

    /** This machine, with the peer `gary`, and build-box, which runs [session]. */
    private suspend fun laptop(dir: Path, session: SessionRecord, inboxes: RigInboxes): PeerSelfRig {
        val there = PeerSelfRig(dir.resolve("build-box"), RigOutside(listOf(session), inboxes))
        val here = PeerSelfRig(dir.resolve("laptop"), RigOutside(machine = RigMachine(there = there)))
        here.peer("gary")
        return here
    }

    private suspend fun PeerSelfRig.say(client: HttpClient, text: String, more: String): RigReply =
        post(client, RIG_SEND, key("gary"), """{"to":"walk-b@build-box","text":"$text",$more}""")

    @Test
    fun `a send pinned to a process that no longer runs there is refused, and one to the running process arrives`(
        @TempDir dir: Path,
    ) = testApplication {
        val inboxes = RigInboxes()
        val rig = laptop(dir, RigSessions.live("walk-b", pid = 42L, procStart = "900"), inboxes)
        application { routing { rig.mount(this) } }

        val gone = rig.say(client, "to the old one", """"pid":41,"procStart":"900"""")
        val reused = rig.say(client, "to a reused pid", """"pid":42,"procStart":"899"""")
        val there = rig.say(client, "to this one", """"pid":42,"procStart":"900"""")

        for (refused in listOf(gone, reused)) {
            assertEquals(HttpStatusCode.Conflict, refused.status, "${refused.body}")
            assertEquals("the target is no longer the process it was resolved to", refused.error)
        }
        assertEquals(HttpStatusCode.Accepted, there.status, "${there.body}")
        assertEquals(listOf("walk-b: to this one"), inboxes.shown.toList())
    }

    @Test
    fun `an id that may have reached a Claude Code session there is not shown to it twice`(@TempDir dir: Path) =
        testApplication {
            val inboxes = RigInboxes(cut)
            val rig = laptop(dir, RigSessions.live("walk-b"), inboxes)
            application { routing { rig.mount(this) } }

            val first = rig.say(client, "once", """"id":"tell-7"""")
            val again = rig.say(client, "once", """"id":"tell-7"""")
            val fresh = rig.say(client, "once", """"id":"tell-8"""")

            assertEquals(HttpStatusCode.BadGateway, first.status, "${first.body}")
            assertEquals(HttpStatusCode.Conflict, again.status, "${again.body}")
            assertTrue(again.error.orEmpty().contains("send under a new id"), "${again.body}")
            assertEquals(HttpStatusCode.Accepted, fresh.status, "${fresh.body}")
            assertEquals(listOf("walk-b: once", "walk-b: once"), inboxes.shown.toList(), "tell-7, then tell-8")
        }

    @Test
    fun `an id that may have reached a Splice peer there goes again, and is then answered as sent`(
        @TempDir dir: Path,
    ) = testApplication {
        val inboxes = RigInboxes(cut)
        val rig = laptop(dir, RigSessions.live("walk-b", kind = "splice-peer"), inboxes)
        application { routing { rig.mount(this) } }

        rig.say(client, "once", """"id":"tell-7"""")
        val again = rig.say(client, "once", """"id":"tell-7"""")
        val repeat = rig.say(client, "once", """"id":"tell-7"""")

        assertEquals(HttpStatusCode.Accepted, again.status, "${again.body}")
        assertEquals("true", JsonScalars.str(repeat.body, "repeat"), "${repeat.body}")
        assertEquals(2, inboxes.shown.size, "the peer's own inbox keeps one copy of the id")
    }
}
