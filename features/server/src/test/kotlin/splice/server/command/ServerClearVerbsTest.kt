// What `splice server` sends the daemon to take a setting back (docs/specs/server-mode.md, F3, F5 and F12): an explicit
// null for the cap, the commands or the budget limit named, which the daemon reads as "the operator set none".
package splice.server.command

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

internal class ServerClearVerbsTest {
    @TempDir lateinit var home: Path

    /** Each request the daemon was sent, as its method and path, with its body. */
    private val asked = mutableListOf<Pair<String, JsonElement>>()
    private val daemon = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val body = exchange.requestBody.use { it.readBytes() }.decodeToString()
            asked += "${exchange.requestMethod} ${exchange.requestURI.path}" to Json.parseToJsonElement(body)
            val answer = """{"scope":"person","name":"ann@team.example","removed":true}""".toByteArray()
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        start()
    }

    @AfterEach
    fun stop() {
        daemon.stop(0)
    }

    /** What `splice server` prints for [args], after it sent the daemon [body] at [route]. */
    private fun sends(route: String, body: String, vararg args: String): String {
        val state = Files.createDirectories(home.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "synthetic-management-key\n")
        val vars = mapOf(
            "HOME" to "$home",
            "SPLICE_CONFIG" to "${home.resolve("splice.toml")}",
            "SPLICE_STATE_DIR" to "$state",
            "SPLICE_CONTROL_PORT" to "${daemon.address.port}",
        )
        val out = StringBuilder()
        val err = StringBuilder()
        val command = ServerCommand(
            TerminalOutput { out.appendLine(it) },
            TerminalOutput { err.appendLine(it) },
            EnvReader { vars[it] },
        )
        assertEquals(0, command.run(args.toList()), err.toString())
        assertEquals(route to Json.parseToJsonElement(body), asked.last())
        return out.toString()
    }

    @Test
    fun `person set default takes a cap or the commands back`() {
        val person = "PUT /api/server/people/ann"
        val caps = arrayOf("--tpm", "default", "--inflight", "2")
        sends(person, """{"tpm":null,"inflight":2}""", "person", "set", "ann", *caps)
        sends(person, """{"commands":null}""", "person", "set", "ann", "--commands", "default")
    }

    @Test
    fun `team set default takes the team's commands back`() {
        sends("PUT /api/server/teams/core", """{"commands":null}""", "team", "set", "core", "--commands", "default")
    }

    @Test
    fun `a name with a space reaches the daemon as it was typed`() {
        for (team in listOf("A B", "A+B")) {
            sends("PUT /api/server/teams/$team", """{"commands":null}""", "team", "set", team, "--commands", "default")
        }
    }

    @Test
    fun `budget remove takes both limits back and says the budget is gone`() {
        val sent = """{"scope":"person","name":"ann","daily_usd":null,"monthly_usd":null}"""
        val said = sends("PUT /api/server/budgets", sent, "budget", "remove", "--person", "ann")
        assertTrue("budget removed" in said, said)
    }

    @Test
    fun `budget set none takes one limit back`() {
        val sent = """{"scope":"team","name":"core","daily_usd":5.0,"monthly_usd":null}"""
        val limits = arrayOf("--daily-usd", "5", "--monthly-usd", "none")
        sends("PUT /api/server/budgets", sent, "budget", "set", "--team", "core", *limits)
    }
}
