// NEW: Dec 29, 2026 (docs/peers.md, "Send as the peer" and "Message a session on another machine"): `splice peer send
// --pid --proc-start` from a shell to a session on another machine. The daemon that is asked where a name is answers
// over HTTP; the other machine holds one session and meets a pin as its peer routes do.
package splice.sessions.command.peer

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.daemonclient.command.VerbExit
import splice.sessions.command.hook.StreamTerminal
import splice.sessions.peercontrol.IdTurn
import splice.sessions.peercontrol.PeerSendRequests
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import splice.share.client.TailnetPeerReply
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val MACHINE = "far-box"

class PeerRemotePinTest {
    @TempDir
    lateinit var dir: Path

    /** walk-a restarted on the other machine: it is pid 18 now. */
    private val elsewhere = OtherMachine(pid = 18, procStart = "900")

    @Test
    fun `a pinned send to a session on another machine does not reach the process that replaced it`() {
        val stale = send("--pid", "17", "--proc-start", "800", "walk-a@$MACHINE", "is the build green?")
        assertEquals(VerbExit.refused(HttpStatus.CONFLICT), stale.code, stale.err)
        assertTrue("the target is no longer the process it was resolved to" in stale.err, stale.err)
        assertEquals(emptyList<String>(), elsewhere.shown)

        val reused = send("--pid", "18", "--proc-start", "800", "walk-a@$MACHINE", "is the build green?")
        assertEquals(VerbExit.refused(HttpStatus.CONFLICT), reused.code, reused.err)
        assertEquals(emptyList<String>(), elsewhere.shown)

        val current = send("--pid", "18", "--proc-start", "900", "walk-a@$MACHINE", "is the build green?")
        assertEquals(VerbExit.DONE, current.code, current.err)
        assertEquals(listOf("walk-a: is the build green?"), elsewhere.shown)
    }

    @Test
    fun `a pin holds when the daemon finds the plain name on another machine`() {
        val stale = send("--pid", "17", "walk-a", "is the build green?")
        assertEquals(VerbExit.refused(HttpStatus.CONFLICT), stale.code, stale.err)
        assertEquals(emptyList<String>(), elsewhere.shown)

        val current = send("--pid", "18", "walk-a", "is the build green?")
        assertEquals(VerbExit.DONE, current.code, current.err)
        assertEquals(listOf("walk-a: is the build green?"), elsewhere.shown)
    }

    /** `splice peer send` as a shell with no peer bound runs it, beside a daemon that finds walk-a on [MACHINE]. */
    private fun send(vararg words: String): Sent {
        val out = StringBuilder()
        val err = StringBuilder()
        val located = """{"where":"machine","peer":"walk-a","machine":"$MACHINE","to":"walk-a"}""".encodeToByteArray()
        val daemon = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        daemon.createContext("/api/peers/locate") { exchange ->
            exchange.sendResponseHeaders(HttpStatus.OK, located.size.toLong())
            exchange.responseBody.use { it.write(located) }
        }
        daemon.start()
        return try {
            val vars = shell(daemon.address.port)
            val env = EnvReader { vars[it] }
            val stdout = TerminalOutput { out.appendLine(it) }
            val stderr = TerminalOutput { err.appendLine(it) }
            val command = PeerCommand(
                stdout,
                stderr,
                env,
                PeerStdin { "" },
                StreamTerminal { true },
                PeerTailnetVerbs(env, stdout, stderr, routes = elsewhere),
            )
            Sent(runBlocking { command.run(listOf("send") + words) }, err.toString())
        } finally {
            daemon.stop(0)
        }
    }

    /** The shell's environment: a daemon on [port], and a `tailscale` that is not logged in. */
    private fun shell(port: Int): Map<String, String> {
        val state = Files.createDirectories(dir.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "test-mgmt-key")
        val config = dir.resolve("splice.toml")
        Files.writeString(config, "[daemon]\nstate_dir = \"$state\"\n")
        val bin = Files.createDirectories(dir.resolve("bin"))
        val tailscale = Files.writeString(bin.resolve("tailscale"), "#!/bin/sh\nexit 1\n")
        Files.setPosixFilePermissions(tailscale, PosixFilePermissions.fromString("rwxr-xr-x"))
        return mapOf(
            "HOME" to dir.toString(),
            "PATH" to bin.toString(),
            "SPLICE_CONFIG" to config.toString(),
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_CONTROL_PORT" to port.toString(),
        )
    }

    private data class Sent(val code: Int, val err: String)

    /** The share listener of [MACHINE], where walk-a runs as [pid]: it reads and meets a pin by the peer routes' own
     *  rule, and [shown] is what walk-a was shown. */
    private class OtherMachine(pid: Long, procStart: String) : RemotePeerRoutes {
        val shown = mutableListOf<String>()
        private val walkA = SessionRecord(
            "id-of-walk-a",
            "walk-a",
            SessionStatus("idle"),
            SessionRoute.Unknown,
            SessionAvailability.LIVE,
            SessionProcess(pid, "/w", 1L, 1L, "/run/x/$pid.sock", procStart = procStart),
            SessionClient("interactive", "2.1.0", 1),
        )

        override suspend fun send(machine: String, port: Int, body: JsonObject): TailnetPeerReply {
            val text = JsonScalars.str(body, "text").orEmpty()
            val request = PeerSendRequests.of(body, text)
            val refusal = request.refusal(body) ?: PeerSendRequests.targetRefusal(walkA, request, IdTurn.Fresh)
            if (refusal != null) {
                return TailnetPeerReply.Answered(HttpStatus.CONFLICT, buildJsonObject { put("error", refusal) })
            }
            shown += "${JsonScalars.str(body, "to")}: $text"
            return TailnetPeerReply.Answered(HttpStatus.ACCEPTED, buildJsonObject { put("msgId", "m-1") })
        }

        override suspend fun list(machine: String, port: Int): TailnetPeerReply = error("nothing is listed here")
    }
}
