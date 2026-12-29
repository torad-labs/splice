// `splice claude check` against a daemon answering over HTTP: an answer that does not say which old commands there are
// proves nothing about them, and one that says there are none is a whole answer.
package splice.setup.claude

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.setup.DaemonRecovery
import splice.setup.DaemonUp
import splice.setup.desktop.UNREADABLE
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Path

class ClaudeCheckTest(@param:TempDir private val home: Path) {
    private val out = mutableListOf<String>()
    private val err = mutableListOf<String>()

    @Test
    fun `an answer without its old commands is refused, and one with none of them is checked`() {
        for (incomplete in listOf("""{"lane":"door"}""", """{"lane":"door","heads":"none"}""")) {
            assertEquals(1, check(incomplete), incomplete)
            assertTrue(out.isEmpty(), "$incomplete: $out")
            assertTrue(UNREADABLE in err.single(), "$incomplete: $err")
            err.clear()
        }
        val _ = check("""{"lane":"door","heads":[]}""")
        assertTrue(err.isEmpty(), err.toString())
        assertEquals("splice: how Claude Code starts here:", out.first())
    }

    private fun check(answer: String): Int {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/claude/heads") { exchange ->
            val bytes = answer.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val vars = mapOf(
                "HOME" to home.toString(),
                "SPLICE_BIN_DIR" to home.resolve("bin").toString(),
                "SPLICE_STATE_DIR" to home.resolve("state").toString(),
                "SPLICE_CONTROL_PORT" to server.address.port.toString(),
            )
            val env = EnvReader(vars::get)
            val _ = MgmtKey(StatePaths(baseOverride = home.resolve("state"), envReader = env)).get()
            val recovery = DaemonRecovery(DaemonUp { true }, DaemonRestart { false })
            return UserHome.within(home) {
                ClaudeCommand(env, { out += it }, { err += it }, recovery).run(listOf("check"))
            }
        } finally {
            server.stop(0)
        }
    }
}
