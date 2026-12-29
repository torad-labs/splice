// NEW: Dec 29, 2026: a receipt for mail to a Desktop Project chat waits for the sender's helper to run again. A sender
// that was registered anew with an inbox of its own has no helper to wait for, so the wait ends and the log says that
// the receipt could not be returned.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerRequest
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue

private const val CHAT = "dp-0123456789abcdef0123456789ab"
private const val WAIT_MS = 20_000L

class DesktopReceiptWaitTest {
    @Test
    fun `the receipt of a sender that no longer runs a helper ends in the log`(@TempDir dir: Path) = testApplication {
        val lines = ConcurrentLinkedQueue<String>()
        val waiting = CompletableDeferred<Unit>()
        val log = LogSink { line ->
            lines += line
            if ("waiting for the receipt helper of gary" in line) waiting.complete(Unit)
        }
        val receipt = CompletableDeferred<DesktopPeerReceipt?>()
        val desktop = DesktopProjectDelivery { _, _, _, _, back -> receipt.complete(back) }
        val rig = PeerSelfRig(dir, RigOutside(listOf(RigSessions.live(CHAT)), desktop = desktop, log = log))
        rig.peer(CHAT)
        rig.peer("gary", owner = rig.self)
        rig.helpers.sockets["gary"] = "/run/x/gary.sock"
        rig.helpers.sockets[CHAT] = "/run/x/chat.sock"
        application { routing { rig.mount(this) } }
        val sent = rig.post(client, RIG_SEND, rig.key("gary"), """{"to":"$CHAT","text":"hi","id":"tell-7"}""")
        assertEquals(HttpStatusCode.Accepted, sent.status, "${sent.body}")
        rig.helpers.stop("gary")

        coroutineScope {
            val back = async { checkNotNull(receipt.await()).send(DeliveryStatus.DELIVERED, null) }
            withTimeout(WAIT_MS) { waiting.await() }
            val native = PeerRequest("gary", dir.toString(), listOf("*"), rig.self, nativeInbox = true)
            rig.store.register(native, emptySet())
            withTimeout(WAIT_MS) { back.await() }
        }

        assertEquals("[desktop-peer] could not return a receipt for tell-7\n", lines.last())
    }
}
