// `splice share status` when this machine shares and its door gives no launch: one still starting opens by itself, and
// any other reason is said as it is, never as starting. The share listener is a stand-in on a real port.
package splice.app.cli.share

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.share.command.ShareCommand
import splice.share.server.ShareReach
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

internal class ShareStatusDoorTest {
    @TempDir lateinit var dir: Path

    /** What the door answers a launch with. */
    @Volatile private var launch: Pair<Int, String> = 200 to "{}"

    private val listener = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val (status, body) = if (exchange.requestURI.path == "/door/launch") {
                launch
            } else {
                200 to """{"machine":"devbox","commands":[]}"""
            }
            exchange.sendResponseHeaders(status, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        start()
    }

    @AfterEach
    fun stop() = listener.stop(0)

    /** The exit code of `splice share status`, and everything it printed. */
    private fun status(): Pair<Int, String> {
        val config = dir.resolve("splice.toml")
        Files.writeString(config, "[share]\nenabled = true\nport = ${listener.address.port}\n")
        val said = StringBuilder()
        val print = TerminalOutput { said.appendLine(it) }
        val env = EnvReader { if (it == "SPLICE_CONFIG") "$config" else null }
        val command = ShareCommand(print, print, env, { error("status restarts nothing") }) { _, _, _ ->
            ShareReach("http://192.168.1.42:3097", emptyList())
        }
        return runBlocking { command.run(listOf("status")) } to said.toString()
    }

    @Test
    fun `a door that answers no launch is said with its reason, and only a starting one as starting`() {
        val (code, said) = status()
        assertNotEquals(0, code, said)
        assertTrue("its door does not answer" in said, said)
        assertFalse("still starting" in said, said)

        launch = 503 to """{"error":{"message":"splice share: devbox's door opens once its heads are up"}}"""
        val (starting, waits) = status()
        assertEquals(0, starting, waits)
        assertTrue("still starting" in waits, waits)
    }
}
