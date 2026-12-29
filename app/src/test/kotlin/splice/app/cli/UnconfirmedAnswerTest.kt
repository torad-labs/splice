// What the verbs that ask the daemon say when its answer does not say what happened. The daemon stands in, because a
// running one cannot be made to answer with half a reply.
package splice.app.cli

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path

class UnconfirmedAnswerTest {
    @TempDir
    lateinit var tmp: Path

    private val said = mutableListOf<String>()
    private val failed = mutableListOf<String>()
    private val daemon = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    @AfterEach
    fun stop() = daemon.stop(0)

    /** The environment of a command whose daemon answers every request with 200 and [body]. */
    private fun answering(body: String): EnvReader {
        daemon.createContext("/") { exchange ->
            val _ = exchange.requestBody.readBytes()
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        daemon.start()
        val state = tmp.resolve("state")
        val _ = MgmtKey(StatePaths(baseOverride = state)).get()
        val env = mapOf(
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_CONTROL_PORT" to daemon.address.port.toString(),
            "SPLICE_CONFIG" to tmp.resolve("splice.toml").toString(),
            "HOME" to tmp.toString(),
        )
        return EnvReader { env[it] }
    }

    @Test
    fun `a fallback the daemon took without saying so is not reported as unchanged`() {
        val command = FallbackCommand(TerminalOutput { said += it }, TerminalOutput { failed += it })

        val ok = command.run(listOf("session-1", "claude-kimi--kimi-1"), answering("{}"))

        assertFalse(ok)
        assertEquals(emptyList<String>(), said)
        assertTrue("may have been made" in failed.single(), "$failed")
        assertFalse("not running" in failed.single(), "$failed")
    }

    @Test
    fun `a limit reset list that is no list is said, not taken for an empty one`() {
        val command = LimitResetCommand(TerminalOutput { said += it }, TerminalOutput { failed += it })

        val ok = command.run(listOf("claude"), answering("""{"logins":false}"""))

        assertFalse(ok)
        assertTrue("gave no limit resets to list" in failed.single(), "$failed")
    }
}
