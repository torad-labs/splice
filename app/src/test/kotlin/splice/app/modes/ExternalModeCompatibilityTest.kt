package splice.app.modes

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.DaemonProcess
import splice.core.server.ModAnswer
import splice.core.server.ModCaller
import splice.core.server.ModRequest
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.modeshost.DaemonModes
import splice.modeshost.ModeMcp
import splice.modeshost.ModeServerRoutes
import splice.modeshost.ModeTools
import java.nio.file.Path

class ExternalModeCompatibilityTest {
    @Test
    fun `a pre-0_7 handler still serves tools and routes without inventing a caller`(@TempDir root: Path) = runTest {
        val fixture = ModFixture(root)
        val bytes = previousModeJar(root)
        fixture.store("previous.jar", bytes)
        fixture.config(
            modRow("previous", "path", "previous.jar", pin(bytes)) +
                "[modes.previous]\non = true\nserver_routes = true\n[modes.previousmcp]\non = true",
        )
        val start = DaemonProcess().prepare(fixture.env)
        val modes = DaemonModes(start.boot.modes.catalog, start.loaded.topology.modes, listOf("acme"), fixture.state)
        doorTools(modes)
        mcpTools(modes)
        serverRoutes(modes)
    }

    private suspend fun doorTools(modes: DaemonModes) {
        val tools = ModeTools(modes, "acme")
        val input = JsonObject(mapOf("value" to JsonPrimitive("hello")))
        val known = AgentSession("s", null, "acme", "model", "door")
        val tool = "mcp__previous__who"
        assertEquals(AgentToolAnswer("door:s:$input", false), tools.answer(tool, input, known))
        val synthetic = known.copy(caller = "unrecognized")
        assertTrue(tools.offer(synthetic).tools.isEmpty())
        assertEquals(AgentToolAnswer("unknown:s:$input", false), tools.answer(tool, input, synthetic))

        assertEquals(
            AgentToolAnswer("mode previous failed: NullPointerException", true),
            tools.answer("mcp__previous__strict", input, synthetic),
        )
    }

    private suspend fun mcpTools(modes: DaemonModes) {
        val input = JsonObject(emptyMap())
        val mcp = ModeMcp { modes }
        suspend fun call(caller: String?, name: String, error: Boolean, expected: String, id: String? = "client") {
            val server = requireNotNull(mcp.server("previousmcp", null, caller))
            val result = server.call(name, input, id)
            assertEquals(JsonPrimitive(error), result["isError"])
            val content = result.getValue("content").jsonArray.single().jsonObject
            assertEquals(expected, content.getValue("text").jsonPrimitive.content)
        }
        call(null, "who", false, "unknown::$input", id = null)
        call("unrecognized", "who", false, "unknown:client:$input")
        call(null, "strict", true, "mode previousmcp failed: NullPointerException")
        call("desktop", "strict", false, "desktop")
        call("head", "reject", true, "declined")
    }

    private fun serverRoutes(modes: DaemonModes) {
        val routes = ModeServerRoutes(modes)
        fun serve(body: String): ModAnswer {
            val caller = ModCaller("member@example.org", null, false)
            val request = ModRequest("POST", listOf("echo"), caller, emptyMap(), emptyMap(), body.encodeToByteArray())
            return routes.answer("previous", request)
        }
        val response = assertInstanceOf(ModAnswer.Answered::class.java, serve("hello")).response
        assertEquals(200, response?.status)
        assertEquals("member@example.org:hello", response?.text())
        val failure = assertInstanceOf(ModAnswer.Failed::class.java, serve("private payload"))
        assertEquals("mode previous failed: IllegalStateException", failure.said)
    }
}
