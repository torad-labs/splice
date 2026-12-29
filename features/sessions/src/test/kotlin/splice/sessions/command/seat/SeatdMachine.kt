// NEW: Dec 29, 2026: a machine for a test of `splice session`: a `seatd` program on the PATH that runs a script the
// test writes, and a daemon that answers its peer list over HTTP.
package splice.sessions.command.seat

import com.sun.net.httpserver.HttpServer
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.wire.HttpStatus
import splice.sessions.command.SessionVerbs
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** What one `splice session` command came to. */
internal data class SeatdMachineRun(val code: Int, val out: List<String>, val err: List<String>)

internal class SeatdMachine(private val dir: Path) {
    /** `splice session [words]`, where `seatd` runs [script] and the daemon lists its peers as [peers]. */
    fun session(script: String, vararg words: String, peers: String = """{"peers":[]}"""): SeatdMachineRun {
        val daemon = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        daemon.createContext("/") { exchange ->
            val listed = exchange.requestURI.path == "/api/peers"
            val body = (if (listed) peers else "{}").encodeToByteArray()
            exchange.sendResponseHeaders(if (listed) HttpStatus.OK else HttpStatus.NOT_FOUND, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        daemon.start()
        return try {
            val vars = environment(script, daemon.address.port)
            val out = mutableListOf<String>()
            val err = mutableListOf<String>()
            val verbs = SessionVerbs(EnvReader { vars[it] }, TerminalOutput(out::add), TerminalOutput(err::add))
            SeatdMachineRun(verbs.session(words.toList()), out, err)
        } finally {
            daemon.stop(0)
        }
    }

    private fun environment(script: String, port: Int): Map<String, String> {
        val state = Files.createDirectories(dir.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "test-mgmt-key")
        val bin = Files.createDirectories(dir.resolve("bin"))
        program(bin.resolve("seatd-pipe"), "exit 0")
        program(bin.resolve("seatd"), script)
        return mapOf(
            "HOME" to dir.toString(),
            "PATH" to bin.toString(),
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_CONTROL_PORT" to port.toString(),
        )
    }

    private fun program(path: Path, script: String) {
        Files.writeString(path, "#!/bin/sh\n$script\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
    }
}
