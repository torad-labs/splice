// NEW: Dec 29, 2026 — a session named by its seatd seat, whose socket a second running session also claims. A message
// to that socket could reach either one, so the seat name gets the same answer as the session's own name.
package splice.sessions.peercontrol

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import java.nio.file.Files
import java.nio.file.Path

class PeerSeatSharedSocketTest {
    @TempDir
    lateinit var dir: Path

    private val seatd = SeatdPeerBridge(
        object : SeatdCommandRunner {
            override suspend fun run(args: List<String>, timeoutMs: Long): SeatdExecResult = SeatdExecResult(
                0,
                """{"ok":true,"command":"list","result":{"seats":[{"seat":"review-desk","pid":4242}]}}""",
                "",
            )
        },
    )

    /** Takes every message; what the sender is told names the session it went to. */
    private val taking = object : PeerOutbox {
        override suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String?) =
            SendOutcome.Submitted("message-1")

        override suspend fun receipt(
            toAddress: String,
            origMsgId: String,
            status: DeliveryStatus,
            detail: String?,
            sender: PeerSender,
        ): Boolean = false
    }

    private val running = object : PeerHelpers {
        override suspend fun start(name: String): Long? = null

        override suspend fun stop(name: String) = Unit

        override fun reload(name: String) = Unit

        override fun running(name: String) = RunningHelper(1L, "/tmp/sender.sock")
    }

    private fun session(name: String?, pid: Long, socket: String) = SessionRecord(
        sessionId = "session-$pid",
        name = name,
        status = SessionStatus(state = "idle"),
        route = SessionRoute.Unknown,
        availability = SessionAvailability.LIVE,
        process = SessionProcess(pid, dir.toString(), null, null, socket),
        client = SessionClient("claude-code", "2.1.282", peerProtocol = 1),
    )

    private suspend fun ApplicationTestBuilder.sender(records: List<SessionRecord>): suspend (String) -> HttpResponse {
        val rig = PeerRouteRig(dir, records, seatd, taking)
        rig.helpers = running
        rig.peer("sender")
        rig.serve(this)
        val key = Files.readString(rig.store.keyFile("sender")).trim()
        return { to ->
            client.post("/api/peers/self/send") {
                header(HttpHeaders.Authorization, "Bearer $key")
                setBody("""{"to": "$to", "text": "hello"}""")
            }
        }
    }

    @Test
    fun `a seat whose socket two running sessions claim is refused like the session's own name`() = testApplication {
        val send = sender(listOf(session("alpha", 4242, "/tmp/one.sock"), session("beta", 4343, "/tmp/one.sock")))

        for (to in listOf("alpha", "review-desk")) {
            val reply = send(to)
            assertEquals(HttpStatusCode.Conflict, reply.status, "$to: ${reply.bodyAsText()}")
            assertTrue("more than one running session answers on the socket of $to" in reply.bodyAsText())
        }
    }

    @Test
    fun `a session with no name, alone on its socket, is sent to under its seat's name`() = testApplication {
        val send = sender(listOf(session(null, 4242, "/tmp/one.sock"), session("beta", 4343, "/tmp/two.sock")))

        val reply = send("review-desk")

        assertEquals(HttpStatusCode.Accepted, reply.status, reply.bodyAsText())
        val to = Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("to").jsonObject
        assertEquals("review-desk", to.getValue("name").jsonPrimitive.content)
        assertEquals("session-4242", to.getValue("sessionId").jsonPrimitive.content)
    }
}
