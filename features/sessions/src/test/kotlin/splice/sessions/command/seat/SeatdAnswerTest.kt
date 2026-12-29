// NEW: Dec 29, 2026: `splice session` over a `seatd` program that exits 0 without saying what it did, as the command
// line runs it: a real process on the PATH, and a daemon that would revoke the seat's peer over HTTP. The shapes are
// the ones `seatd <verb> --json` prints: {"ok":true,"command":…,"result":{…}}.
package splice.sessions.command.seat

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.wire.HttpStatus
import splice.sessions.command.SessionVerbs
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class SeatdAnswerTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a stop whose answer does not say it stopped revokes no peer and is not reported as stopped`() {
        val answers = listOf(
            "",
            "stopping",
            """{"command":"stop","result":{"killed":true}}""",
            """{"ok":"true","command":"stop","result":{"killed":true}}""",
            """{"ok":true,"command":"stop","result":"killed"}""",
        )
        for (answer in answers) {
            val ran = session(answer, "stop", "worker-1")
            assertEquals(1, ran.code, "<$answer> ${ran.out}")
            assertEquals(emptyList<String>(), ran.revoked, "<$answer>")
            assertEquals(emptyList<String>(), ran.out, "<$answer>")
            assertTrue("could not be read" in ran.err.single(), ran.err.toString())
        }
    }

    @Test
    fun `a stop seatd reports as done revokes the peer`() {
        for (killed in listOf(true, false)) {
            val ran = session("""{"ok":true,"command":"stop","result":{"killed":$killed}}""", "stop", "worker-1")
            assertEquals(0, ran.code, ran.err.toString())
            assertEquals(listOf("DELETE /api/peers/worker-1"), ran.revoked)
            assertEquals(listOf("stopped worker-1 (peer revoked)"), ran.out)
        }
    }

    @Test
    fun `a list with no answer is not a machine with no sessions`() {
        val ran = session("", "list")
        assertEquals(1, ran.code)
        assertEquals(emptyList<String>(), ran.out)
        assertTrue("could not be read" in ran.err.single(), ran.err.toString())
    }

    /** `splice session [words]` with a `seatd` on the PATH that prints [answer] and exits 0. */
    private fun session(answer: String, vararg words: String): Ran {
        val revoked = mutableListOf<String>()
        val daemon = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        daemon.createContext("/") { exchange ->
            val deletes = exchange.requestMethod == "DELETE"
            if (deletes) revoked += "${exchange.requestMethod} ${exchange.requestURI.rawPath}"
            val body = "{}".encodeToByteArray()
            exchange.sendResponseHeaders(if (deletes) HttpStatus.OK else HttpStatus.NOT_FOUND, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        daemon.start()
        return try {
            val vars = machine(answer, daemon.address.port)
            val out = mutableListOf<String>()
            val err = mutableListOf<String>()
            val verbs = SessionVerbs(EnvReader { vars[it] }, TerminalOutput(out::add), TerminalOutput(err::add))
            Ran(verbs.session(words.toList()), out, err, revoked)
        } finally {
            daemon.stop(0)
        }
    }

    private fun machine(answer: String, port: Int): Map<String, String> {
        val state = Files.createDirectories(dir.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "test-mgmt-key")
        val reply = Files.writeString(dir.resolve("answer"), answer)
        val bin = Files.createDirectories(dir.resolve("bin"))
        program(bin.resolve("seatd-pipe"), "exit 0")
        program(bin.resolve("seatd"), "exec /bin/cat '$reply'")
        return mapOf(
            "HOME" to dir.toString(),
            "PATH" to bin.toString(),
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_CONTROL_PORT" to port.toString(),
        )
    }

    private fun program(path: Path, line: String) {
        Files.writeString(path, "#!/bin/sh\n$line\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private data class Ran(val code: Int, val out: List<String>, val err: List<String>, val revoked: List<String>)
}
