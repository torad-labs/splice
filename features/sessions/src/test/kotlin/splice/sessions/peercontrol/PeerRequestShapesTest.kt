// NEW: Dec 29, 2026 — requests to the peer routes whose values have the wrong shape, and the row of a peer whose pid
// two registrations carry.
package splice.sessions.peercontrol

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.store.PeerLimit
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peerhost.codex.CodexStandInAppServer
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import java.nio.file.Path

class PeerRequestShapesTest {
    @TempDir
    lateinit var dir: Path

    private suspend fun attach(client: HttpClient, home: String, cwd: String, more: String = ""): HttpResponse =
        client.post("/api/peers/codex") {
            setBody("""{"thread": "$THREAD", "home": "$home", "cwd": "$cwd"$more}""")
        }

    @Test
    fun `an attach with a path that is no absolute path is a bad request, not an unreachable thread`() =
        testApplication {
            PeerRouteRig(dir).serve(this)
            val nul = "/tmp/\\u0000"

            for (home in listOf(nul, "codex-home")) {
                val reply = attach(client, home, dir.toString())
                assertEquals(HttpStatusCode.BadRequest, reply.status, "$home: ${reply.bodyAsText()}")
                assertTrue("home must be an absolute path" in reply.bodyAsText(), reply.bodyAsText())
            }
            for (cwd in listOf(nul, "work")) {
                val reply = attach(client, dir.toString(), cwd)
                assertEquals(HttpStatusCode.BadRequest, reply.status, "$cwd: ${reply.bodyAsText()}")
                assertTrue("cwd must be an absolute path" in reply.bodyAsText(), reply.bodyAsText())
            }
            val unreachable = attach(client, dir.toString(), dir.toString())
            assertEquals(HttpStatusCode.Conflict, unreachable.status, unreachable.bodyAsText())
        }

    @Test
    fun `an attach whose owner is not an object makes no peer`() = testApplication {
        val rig = PeerRouteRig(dir)
        rig.serve(this)
        val socket = dir.resolve("app-server-control/app-server-control.sock")

        CodexStandInAppServer(socket, THREAD).use {
            for (owner in listOf("[]", "null", "\"codex\"")) {
                val reply = attach(client, dir.toString(), dir.toString(), """, "owner": $owner""")
                assertEquals(HttpStatusCode.BadRequest, reply.status, "$owner: ${reply.bodyAsText()}")
                assertTrue(rig.store.list().isEmpty(), "$owner made a peer with no owner")
            }
            val whole = attach(client, dir.toString(), dir.toString())
            assertEquals(HttpStatusCode.Created, whole.status, whole.bodyAsText())
        }
    }

    @Test
    fun `a limit reset given as text keeps the peer's own limit`() = testApplication {
        val rig = PeerRouteRig(dir)
        rig.peer("talker")
        rig.serve(this)
        client.put("/api/peers/talker/limit") { setBody("""{"perMinute": 5, "burst": 2}""") }

        val reply = client.put("/api/peers/talker/limit") { setBody("""{"default": "true"}""") }

        assertEquals(HttpStatusCode.BadRequest, reply.status, reply.bodyAsText())
        assertEquals(PeerLimit(5, 2), PeerLimits(rig.store).of("talker"))
        val reset = client.put("/api/peers/talker/limit") { setBody("""{"default": true}""") }
        assertEquals(HttpStatusCode.OK, reset.status, reset.bodyAsText())
    }

    @Test
    fun `a listed peer's socket is its owner's, not that of a record left by an earlier process of the pid`() =
        testApplication {
            val owner = checkNotNull(PeerOwnerProcesses().capture(ProcessHandle.current().pid()))
            val records = listOf(
                session(owner.pid, "earlier-start", "/tmp/earlier.sock"),
                session(owner.pid, owner.procStart, "/tmp/owner.sock"),
            )
            val rig = PeerRouteRig(dir, records)
            val request = PeerRequest("native", dir.toString(), listOf("*"), owner, true, "claude-code")
            rig.store.register(request, emptySet())
            rig.serve(this)

            val reply = client.get("/api/peers")

            val rows = Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("peers").jsonArray
            val row = rows.single().jsonObject
            assertEquals("/tmp/owner.sock", row.getValue("socket").jsonPrimitive.content)
            assertEquals("true", row.getValue("alive").jsonPrimitive.content)
        }

    private fun session(pid: Long, start: String, socket: String) = SessionRecord(
        sessionId = "session-$start",
        name = "session-$start",
        status = SessionStatus(state = "idle"),
        route = SessionRoute.Unknown,
        availability = SessionAvailability.LIVE,
        process = SessionProcess(pid, dir.toString(), null, null, socket, procStart = start),
        client = SessionClient("claude-code", "2.1.282", peerProtocol = 1),
    )
}

private const val THREAD = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f"
