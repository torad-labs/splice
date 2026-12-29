// NEW: Dec 29, 2026: a Desktop Project chat marks its mail read, and the writer's receipt has to wait for the chat's
// helper. The mail is read from the moment the ack is taken: what happens to the chat's registration during the wait
// takes nothing back, and a letter that comes during it is neither read nor reported as delivered. The delivery and
// the receipt are the daemon's own; the stand-ins are the helper that comes late and the writer's socket.
package splice.app.desktop

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.RecoveredReceiptFactory
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peercontrol.PeerHelpers
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSelfRoutes
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.RunningHelper
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

private const val CHAT = "dp-0123456789abcdef0123456789ab"
private const val ACK = "/api/peers/self/inbox/ack"

class DesktopInboxAckReceiptTest {
    @TempDir
    lateinit var dir: Path

    private val log = LogSink { }
    private val store by lazy { PeerStore(dir.resolve("settings")) }
    private val mail by lazy { PeerMailbox(store, dir.resolve("state"), log) }

    /** The writer's socket: each receipt it was sent, by the id of its letter. */
    private val receipts = ConcurrentLinkedQueue<Pair<String, DeliveryStatus>>()
    private val writer = object : PeerOutbox {
        override suspend fun send(
            target: SessionRecord,
            text: String,
            sender: PeerSender,
            msgId: String?,
        ): SendOutcome = SendOutcome.Failed("this test sends nothing")

        override suspend fun receipt(
            toAddress: String,
            origMsgId: String,
            status: DeliveryStatus,
            detail: String?,
            sender: PeerSender,
        ): Boolean = receipts.add(origMsgId to status)
    }

    /** What happens to the chat while its receipt waits. */
    private fun interface During {
        suspend fun happens()
    }

    /** The chat's helper is not up when the receipt first asks for it, and is when it asks again. */
    private class LateHelper(private val during: During) : PeerHelpers {
        private val asked = AtomicInteger()

        override suspend fun start(name: String): Long? = null

        override suspend fun stop(name: String) = Unit

        override fun reload(name: String) = Unit

        override fun running(name: String): RunningHelper? {
            val before = asked.getAndIncrement()
            if (before == 1) runBlocking { during.happens() }
            return if (before == 0) null else RunningHelper(1L, "/run/x/chat.sock")
        }
    }

    private fun letter(seq: Long, id: String) {
        val row = buildJsonObject {
            put("seq", seq)
            put("at", 1_000L + seq)
            put("kind", "message")
            put("id", id)
            put("auth", "token")
            putJsonObject("from") {
                put("name", "gary")
                put("claimedName", "gary")
                put("check", "registered")
                put("address", "uds:/run/x/gary.sock")
            }
            put("text", "are you there?")
        }
        val journal = Files.createDirectories(dir.resolve("state/peers/$CHAT")).resolve("journal.jsonl")
        Files.writeString(journal, "$row\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    private suspend fun register() {
        store.register(PeerRequest(CHAT, dir.toString(), listOf("*")), emptySet())
    }

    private fun parts(during: During): PeerParts {
        val registry = SessionRegistry(dir.resolve("sessions"), RouteOfPid { SessionRoute.Unknown })
        val services = PeerServices(LateHelper(during), mail)
        val receiving = PeerParts(store, registry, writer, PeerServiceSource { services }, log)
        val delivery = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { mail },
            log = log,
            store = store,
            receiptFor = RecoveredReceiptFactory { peer, id, sender, address ->
                receiving.desktopReceipt(peer, id, sender, address)
            },
        )
        return receiving.copy(desktopDelivery = delivery)
    }

    /** The answer to an ack through [through], with [during] happening while the first receipt waits. */
    private fun acked(through: Long, during: During): Pair<HttpStatusCode, String> {
        var answer: Pair<HttpStatusCode, String>? = null
        testApplication {
            register()
            letter(1L, "first")
            val key = Files.readString(store.keyFile(CHAT)).trim()
            val own = PeerSelfRoutes(parts(during))
            application {
                routing {
                    post(ACK) {
                        val peer = checkNotNull(store.principal(call.request.headers[HttpHeaders.Authorization]))
                        own.ack(call, peer)
                    }
                }
            }
            val reply = client.post(ACK) {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"through":$through}""")
            }
            answer = reply.status to reply.bodyAsText()
        }
        return checkNotNull(answer)
    }

    @Test
    fun `mail reported as delivered is read, also when the chat was registered anew before its receipt went`() {
        val answer = acked(through = 1L) {
            store.revoke(CHAT)
            register()
        }

        assertEquals(HttpStatusCode.OK to """{"read":1}""", answer)
        assertEquals(listOf("first" to DeliveryStatus.DELIVERED), receipts.toList())
        assertEquals(1L, mail.readCursor(CHAT))
    }

    @Test
    fun `mail reported as delivered is read, also when the chat's key was rotated before its receipt went`() {
        val answer = acked(through = 1L) { store.rotate(CHAT) }

        assertEquals(HttpStatusCode.OK to """{"read":1}""", answer)
        assertEquals(listOf("first" to DeliveryStatus.DELIVERED), receipts.toList())
        assertEquals(1L, mail.readCursor(CHAT))
    }

    @Test
    fun `a letter that comes while the receipt waits stays unread and is not reported as delivered`() {
        val answer = acked(through = 99L) { letter(2L, "second") }

        assertEquals(HttpStatusCode.OK to """{"read":1}""", answer)
        assertEquals(listOf("first" to DeliveryStatus.DELIVERED), receipts.toList())
        assertEquals(1L, mail.counts(CHAT).unread)
    }
}
