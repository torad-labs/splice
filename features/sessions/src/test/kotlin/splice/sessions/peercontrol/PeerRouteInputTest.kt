// NEW: Dec 29, 2026: what a peer route is sent from outside and must not trust: a relay's cwd, the number of lines a
// tool asks for, and a registry record that carries a pid the kernel has since given to another process.
package splice.sessions.peercontrol

import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.sessions.registry.SessionRecord
import java.nio.file.Path

class PeerRouteInputTest {
    @Test
    fun `a relay whose cwd is no path is answered 400, and its next line is served`(@TempDir dir: Path) =
        testApplication {
            val rig = PeerSelfRig(dir)
            application { routing { rig.mount(this) } }
            // the launcher's own last words, which the route knows a relay by
            val relay = ProcessBuilder("/bin/sh", "-c", "read _", "peer", "mcp").start()
            try {
                val answers = listOf("/w\u0000", dir.toString()).map { cwd ->
                    client.submitForm(
                        PEER_MCP_RELAY_ENDPOINT,
                        parameters {
                            append("pid", "${relay.pid()}")
                            append("line", """{"jsonrpc":"2.0","id":1,"method":"ping"}""")
                            append("cwd", cwd)
                        },
                    )
                }
                val seen = answers.map { it.bodyAsText() }
                assertEquals(listOf(HttpStatusCode.BadRequest, HttpStatusCode.OK), answers.map { it.status }, "$seen")
            } finally {
                relay.destroyForcibly().waitFor()
            }
        }

    @Test
    fun `more lines than a number holds reads the seat as if none were asked for`(@TempDir dir: Path) =
        testApplication {
            val seatd = RigSeatd(listOf("seat-a"))
            val rig = PeerSelfRig(dir, RigOutside(seatd = seatd))
            rig.caller()
            application { routing { rig.mount(this) } }

            for (lines in listOf("2147483648", "4294967297", "50")) {
                val asked = """{"to":"seat-a","capture":true,"lines":$lines}"""
                val answer = rig.tool(client, rig.key("caller"), "read_peer_session", asked)
                assertEquals("scrollback", JsonScalars.str(answer["capture"]?.jsonObject, "text"), "$lines: $answer")
            }
            val captures = seatd.ran.filter { it.startsWith("capture") }
            assertEquals(listOf("capture seat-a", "capture seat-a", "capture seat-a --lines 50"), captures)
        }

    @Test
    fun `a register answers its owner's own socket, not that of a process the pid named before`(@TempDir dir: Path) {
        val self = PeerSelfRig(dir.resolve("self")).self
        val earlier = RigSessions.live("earlier", self.pid, procStart = "1")
        val own = RigSessions.live("own", self.pid, self.procStart)
        val ownSocket = own.copy(process = own.process.copy(messagingSocketPath = "/run/x/own.sock"))

        assertEquals(null, registered(dir.resolve("reused"), listOf(earlier)))
        assertEquals("/run/x/own.sock", registered(dir.resolve("both"), listOf(earlier, ownSocket)))
    }

    /** The socket a register of a native inbox owned by this process is answered with. */
    private fun registered(dir: Path, records: List<SessionRecord>): String? {
        var socket: String? = null
        testApplication {
            val rig = PeerSelfRig(dir, RigOutside(records))
            application { routing { rig.mount(this) } }
            val owner = with(rig.self) { """{"pid":$pid,"procStart":"$procStart","pidDomain":"$pidDomain"}""" }
            val body = """{"name":"gary","nativeInbox":true,"owner":$owner}"""
            val answer = rig.post(client, "/api/peers", "", body)
            assertEquals(HttpStatusCode.Created, answer.status, "${answer.body}")
            socket = JsonScalars.str(answer.body, "socket")
        }
        return socket
    }
}
