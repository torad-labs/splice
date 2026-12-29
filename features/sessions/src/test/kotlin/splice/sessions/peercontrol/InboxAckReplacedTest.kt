// NEW: Dec 29, 2026: POST /api/peers/self/inbox/ack whose body arrives late. The key was good when the request came;
// a peer registered under the name since then has mail of its own, and the old peer's ack does not mark it read.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.journal.JournalRecords
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.SenderCheck
import java.nio.file.Path

private const val PROJECT = "dp-0123456789abcdef0123456789ab"

class InboxAckReplacedTest {
    private fun PeerSelfRig.letter(dir: Path, name: String) {
        val from = SenderCheck("walk-a", null, null, "walk-a", registered = false)
        val entry = JournalRecords.MessageEntry("tell-1", from, null, "are you there?", bytes = 14)
        PeerJournal(PeerStateFiles(dir.resolve("state"), name).dir, LogSink { }).appendMessage(entry)
        assertEquals(1L, mail.counts(name).unread)
    }

    @Test
    fun `an ack whose peer was replaced before its body came marks nothing read`(@TempDir dir: Path) =
        testApplication {
            val rig = PeerSelfRig(dir)
            rig.peer("gary")
            rig.letter(dir, "gary")
            val old = rig.key("gary")
            application {
                receivePipeline.intercept(ApplicationReceivePipeline.Before) {
                    rig.store.revoke("gary")
                    rig.peer("gary")
                }
                routing { rig.mount(this) }
            }

            val answer = rig.post(client, RIG_INBOX_ACK, old, """{"through":1}""")

            assertEquals(HttpStatusCode.Unauthorized, answer.status, "${answer.body}")
            assertEquals(0L, rig.mail.readCursor("gary"), "the new peer's message is still unread")
        }

    @Test
    fun `a Project chat replaced while its writers are told keeps its mail unread`(@TempDir dir: Path) =
        testApplication {
            lateinit var rig: PeerSelfRig
            val desktop = object : DesktopProjectDelivery {
                override fun deliver(
                    peer: String,
                    msgId: String,
                    senderName: String,
                    text: String,
                    receipt: DesktopPeerReceipt?,
                ) = Unit

                override suspend fun acknowledge(peer: String, after: Long, through: Long) {
                    rig.store.revoke(peer)
                    rig.peer(peer)
                }
            }
            rig = PeerSelfRig(dir, RigOutside(desktop = desktop))
            rig.peer(PROJECT)
            rig.letter(dir, PROJECT)
            application { routing { rig.mount(this) } }

            val answer = rig.post(client, RIG_INBOX_ACK, rig.key(PROJECT), """{"through":1}""")

            assertEquals(HttpStatusCode.Unauthorized, answer.status, "${answer.body}")
            assertEquals(0L, rig.mail.readCursor(PROJECT))
        }

    @Test
    fun `an ack of the peer that is still there marks its mail read`(@TempDir dir: Path) = testApplication {
        val rig = PeerSelfRig(dir)
        rig.peer("gary")
        rig.letter(dir, "gary")
        application { routing { rig.mount(this) } }

        val answer = rig.post(client, RIG_INBOX_ACK, rig.key("gary"), """{"through":1}""")

        assertEquals(1L, JsonScalars.long(answer.body, "read"), "${answer.body}")
        assertEquals(0L, rig.mail.counts("gary").unread)
    }
}
