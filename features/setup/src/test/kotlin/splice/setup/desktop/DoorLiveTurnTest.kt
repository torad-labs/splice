// The live turn `splice add` and `splice setup` end on goes through the gateway's door as a `claude` session's turn
// does: POST /door/v1/messages on the control port, under the terminal's door key, naming the model as `/model` names
// it. A fake door on a free port stands in for the daemon; what it received and what the check said are the claims.
package splice.setup.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.desktop.lane.TerminalKey
import splice.setup.DaemonUp
import splice.setup.TestHost
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class DoorLiveTurnTest {

    /** One request the fake door received: its path, its bearer and its body. */
    private data class Received(val path: String, val bearer: String?, val body: String)

    private val received = CopyOnWriteArrayList<Received>()

    @Test
    fun `the turn reaches the door under the terminal key on the model as claude names it`(@TempDir dir: Path) =
        door(dir, 200, """{"content":[{"type":"text","text":"pong"}]}""") { env ->
            val result = DoorLiveTurn(DaemonUp { true }, TestHost.err).invoke("fw", "claude-fw--m", env)
            assertTrue(result.ok, result.detail)
            assertEquals("the gateway answered a turn on claude-fw--m", result.detail)
            val sent = received.single()
            assertEquals("/door/v1/messages", sent.path)
            val key = TerminalKey(StatePaths(envReader = env)) {}.held.get()
            assertEquals("Bearer $key", sent.bearer)
            val body = Json.parseToJsonElement(sent.body).jsonObject
            assertEquals("claude-fw--m", body.getValue("model").jsonPrimitive.content)
        }

    @Test
    fun `only the requested word on its own passes the check`(@TempDir dir: Path) {
        val replies = listOf("Pong." to true, "sponge" to false, "You asked me to say pong, but I can't." to false)
        for ((text, passes) in replies) {
            door(dir, 200, """{"content":[{"type":"text","text":"$text"}]}""") { env ->
                val result = DoorLiveTurn(DaemonUp { true }, TestHost.err).invoke("fw", "claude-fw--m", env)
                assertEquals(passes, result.ok, "$text: ${result.detail}")
            }
        }
    }

    @Test
    fun `a refusal at the door fails the check and names its status`(@TempDir dir: Path) =
        door(dir, 400, REFUSAL) { env ->
            val result = DoorLiveTurn(DaemonUp { true }, TestHost.err).invoke("fw", "claude-fw--m", env)
            assertFalse(result.ok)
            assertEquals("the gateway answered HTTP 400 for claude-fw--m", result.detail)
        }

    @Test
    fun `no daemon is no turn`(@TempDir dir: Path) = door(dir, 200, "{}") { env ->
        val result = DoorLiveTurn(DaemonUp { false }, TestHost.err).invoke("fw", "claude-fw--m", env)
        assertFalse(result.ok)
        assertEquals("the daemon isn't running and couldn't be started", result.detail)
        assertTrue(received.isEmpty(), "a turn was sent with no daemon")
    }

    /** A fake door answering every request with [status] and [reply], and an environment whose splice.toml names its
     *  port as the control port, with the config and the state folder under [root]. */
    private fun door(root: Path, status: Int, reply: String, block: (EnvReader) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            received += Received(
                exchange.requestURI.path,
                exchange.requestHeaders.getFirst("Authorization"),
                exchange.requestBody.readBytes().decodeToString(),
            )
            val bytes = reply.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val config = root.resolve("splice.toml")
            Files.writeString(config, "[daemon]\ncontrol_port = ${server.address.port}\n")
            val state = root.resolve("state").toString()
            val vars = mapOf("SPLICE_CONFIG" to config.toString(), "SPLICE_STATE_DIR" to state)
            block(EnvReader { vars[it] })
        } finally {
            server.stop(0)
        }
    }
}

/** A refusal as the door words an upstream's, in Anthropic's error shape. */
private const val REFUSAL = """{"type":"error","error":{"type":"invalid_request_error","message":"upstream said no"}}"""
