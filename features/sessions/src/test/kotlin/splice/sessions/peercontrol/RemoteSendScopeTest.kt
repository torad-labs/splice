// NEW: Dec 29, 2026: a send to a session on another machine first asks the owner's other machines what runs there,
// which takes a while. The sender's registration and sendTo are read after that, as a local send reads them last.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.share.client.RemotePeer
import java.nio.file.Path

class RemoteSendScopeTest {
    /** By its whole address, and by the plain name nothing here answers to. */
    private val targets = listOf("walk-b@build-box", "walk-b")

    @Test
    fun `a peer revoked while the other machines are asked sends nothing there`(@TempDir dir: Path) {
        for (to in targets) {
            lateinit var rig: PeerSelfRig
            val machine = machine { rig.store.revoke("gary") }
            rig = PeerSelfRig(dir.resolve(to), RigOutside(machine = machine))

            val answer = sent(rig, to)

            assertEquals(HttpStatusCode.Unauthorized, answer.status, "$to: ${answer.body}")
            assertTrue(machine.posted.isEmpty(), to)
        }
    }

    @Test
    fun `a peer whose sendTo was narrowed while the other machines are asked sends nothing outside it`(
        @TempDir dir: Path,
    ) {
        for (to in targets) {
            lateinit var rig: PeerSelfRig
            val machine = machine { rig.peer("gary", listOf("walk-a")) }
            rig = PeerSelfRig(dir.resolve(to), RigOutside(machine = machine))

            val answer = sent(rig, to)

            assertEquals(HttpStatusCode.Forbidden, answer.status, "$to: ${answer.body}")
            assertTrue(machine.posted.isEmpty(), to)
        }
    }

    @Test
    fun `a repeat of a sent id is not answered to a peer revoked while the other machines are asked`(
        @TempDir dir: Path,
    ) = testApplication {
        lateinit var rig: PeerSelfRig
        var revoking = false
        val machine = machine { if (revoking) rig.store.revoke("gary") }
        rig = PeerSelfRig(dir, RigOutside(machine = machine))
        rig.peer("gary")
        val key = rig.key("gary")
        application { routing { rig.mount(this) } }
        val body = """{"to":"walk-b@build-box","text":"hi","id":"tell-7"}"""
        assertEquals(HttpStatusCode.Accepted, rig.post(client, RIG_SEND, key, body).status)

        revoking = true
        val repeat = rig.post(client, RIG_SEND, key, body)

        assertEquals(HttpStatusCode.Unauthorized, repeat.status, "${repeat.body}")
        assertEquals(setOf("error"), repeat.body.keys, "nothing of the earlier send is told")
    }

    private fun machine(looking: Meanwhile) = RigMachine(listOf(RemotePeer("walk-b", "build-box")), looking)

    private fun sent(rig: PeerSelfRig, to: String): RigReply {
        var answer: RigReply? = null
        testApplication {
            rig.peer("gary")
            application { routing { rig.mount(this) } }
            answer = rig.post(client, RIG_SEND, rig.key("gary"), """{"to":"$to","text":"hi"}""")
        }
        return checkNotNull(answer)
    }
}
