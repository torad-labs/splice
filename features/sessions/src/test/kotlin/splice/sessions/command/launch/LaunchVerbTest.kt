// NEW: Dec 29, 2026: `splice launch claude` as the command line runs it: splice.toml on disk, a `seatd` program on the
// PATH, and a daemon that takes the opening brief over HTTP.
package splice.sessions.command.launch

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.sessions.command.SessionVerbs
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

// Far past what a launch takes, so only one that never ends reaches it.
private const val DEADLINE_SECONDS = 30L
private const val UNREADABLE_TOML = "[launch.profiles.work\nmodels = 3\n"
private const val NO_PROFILE_TOML = ""

class LaunchVerbTest {
    @TempDir
    lateinit var dir: Path

    /** The briefs the daemon was sent, and what happens as it answers the first: the seat has no peer yet. */
    private val briefs = ConcurrentLinkedQueue<String>()
    private var onFirstBrief = Runnable { }

    @Test
    fun `a profile asked for with a splice toml that cannot be read is not called a missing profile`() {
        val ran = launch(UNREADABLE_TOML, "claude", "--profile", "work")
        assertEquals(1, ran.code)
        val said = ran.err.joinToString("\n")
        assertTrue("could not be read" in said, said)
        assertTrue("splice check-config" in said, said)
        assertFalse("add a [launch.profiles.work]" in said, said)
    }

    @Test
    fun `a profile that a readable splice toml does not hold is still explained`() {
        val ran = launch(NO_PROFILE_TOML, "claude", "--profile", "work")
        assertEquals(1, ran.code)
        assertTrue("add a [launch.profiles.work]" in ran.err.single(), ran.err.toString())
    }

    @Test
    fun `an interrupted launch stops trying to deliver its brief`() {
        val task = FutureTask {
            launch(NO_PROFILE_TOML, "claude", "--name", "worker-1", "--detach", "--brief", "start here")
        }
        val command = Thread.ofPlatform().unstarted(task)
        onFirstBrief = Runnable { command.interrupt() }
        command.start()
        val ran = task.get(DEADLINE_SECONDS, TimeUnit.SECONDS)
        assertEquals(listOf("start here"), briefs.toList(), "the brief was sent after the launch was interrupted")
        assertEquals(1, ran.code, ran.out.toString())
        assertTrue(ran.err.any { "splice peer send worker-1" in it }, ran.err.toString())
    }

    /** `splice launch [words]` from a session bound to a peer. */
    private fun launch(toml: String, vararg words: String): Ran {
        val daemon = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        daemon.createContext("/") { exchange ->
            val asked = exchange.requestBody.readBytes().decodeToString()
            val isBrief = exchange.requestURI.path == "/api/peers/self/send"
            val isFirst = isBrief && briefs.isEmpty()
            if (isBrief) {
                briefs += JsonScalars.str(JsonScalars.objectOrNull(Json, asked), "text").orEmpty()
            }
            if (isFirst) onFirstBrief.run()
            val sent = isBrief && !isFirst
            val body = (if (sent) """{"msgId":"m-1"}""" else """{"error":"no such session"}""").encodeToByteArray()
            exchange.sendResponseHeaders(if (sent) HttpStatus.OK else HttpStatus.NOT_FOUND, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        daemon.start()
        return try {
            val vars = environment(toml, daemon.address.port)
            val out = mutableListOf<String>()
            val err = mutableListOf<String>()
            val verbs = SessionVerbs(EnvReader { vars[it] }, TerminalOutput(out::add), TerminalOutput(err::add))
            val none = DesktopBeside { error("this test launches no desktop app") }
            val code = verbs.launch(words.toList(), DesktopApps(none, none))
            Ran(code, out, err)
        } finally {
            daemon.stop(0)
        }
    }

    /** The rest of splice.toml is [toml]. */
    private fun environment(toml: String, port: Int): Map<String, String> {
        val state = Files.createDirectories(dir.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "test-mgmt-key")
        val share = Files.createDirectories(dir.resolve("share"))
        program(share.resolve("splice-launch"), "exit 0")
        val bin = Files.createDirectories(dir.resolve("bin"))
        program(bin.resolve("seatd-pipe"), "exit 0")
        program(bin.resolve("seatd"), """echo '{"ok":true,"command":"start","result":{"pid":12}}'""")
        val config = dir.resolve("splice.toml")
        Files.writeString(config, "[daemon]\nstate_dir = \"$state\"\n$toml")
        return mapOf(
            "HOME" to dir.toString(),
            "PATH" to bin.toString(),
            "SPLICE_CONFIG" to config.toString(),
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_SHARE_DIR" to share.toString(),
            "SPLICE_CONTROL_PORT" to port.toString(),
            "SPLICE_PEER_KEY_FILE" to Files.writeString(dir.resolve("caller.key"), "caller-key\n").toString(),
        )
    }

    private fun program(path: Path, script: String) {
        Files.writeString(path, "#!/bin/sh\n$script\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private data class Ran(val code: Int, val out: List<String>, val err: List<String>)
}
