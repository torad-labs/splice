// The tableapp mode as an MCP client meets it: `render_table` called over HTTP on its `/mcp/tableapp` address, behind
// the control guard, answering the plain-text table a client that draws no MCP App shows.
package splice.app.modes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.McpLaunchFolders
import splice.app.control.mount.McpMount
import splice.control.mcp.McpHost
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import splice.core.mode.ModeSetting
import splice.modes.api.ModeCatalogReader
import splice.modeshost.DaemonModes
import splice.modeshost.ModeMcp
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path

class TableAppServedTest {
    @TempDir
    lateinit var state: Path

    @Test
    fun `an escaped pipe stays in its cell and the row keeps its last value`() {
        val table = "| Pattern | Use |\n| --- | --- |\n| a\\|b | z |\nc\\|d | y\\|"

        assertEquals("Pattern | Use\n------- | ---\na\\|b | z\nc\\|d | y\\|", rendered(table))
    }

    /** The text `render_table` answers for [markdown], called as an MCP client calls it. */
    private fun rendered(markdown: String): String {
        var text = ""
        testApplication {
            val paths = StatePaths(baseOverride = state.resolve("served"))
            val guard = ControlAuth(MgmtKey(paths), log = {}).guard()
            val catalog = ModeCatalogReader(Thread.currentThread().contextClassLoader).read()
            val modes = DaemonModes(catalog, mapOf("tableapp" to ModeSetting(on = true)), listOf("acme"), state)
            val sharing =
                McpSharing(true, emptySet(), "http://127.0.0.1:1/mcp/", guard.mcpAccessKey, DirectoryProbe { false })
            val host = McpHost(sharing, { JsonObject(emptyMap()) }, log = {}, inProcess = ModeMcp { modes })
            application { routing { McpMount(host, guard, McpLaunchFolders(null, statePaths = paths)).register(this) } }

            suspend fun rpc(method: String, params: JsonObject, session: String) = client.post("/mcp/tableapp") {
                bearerAuth(guard.mcpAccessKey())
                header("Mcp-Session-Id", session)
                setBody(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", "table")
                        put("method", method)
                        put("params", params)
                    }.toString(),
                )
            }
            val opened = rpc(
                "initialize",
                buildJsonObject {
                    put("protocolVersion", "2025-11-25")
                    put("capabilities", JsonObject(emptyMap()))
                },
                "fake",
            )
            assertEquals(HttpStatusCode.OK, opened.status, opened.bodyAsText())
            val called = rpc(
                "tools/call",
                buildJsonObject {
                    put("name", "render_table")
                    put("arguments", buildJsonObject { put("markdown", markdown) })
                },
                checkNotNull(opened.headers["Mcp-Session-Id"]),
            )
            assertEquals(HttpStatusCode.OK, called.status, called.bodyAsText())
            val result = Json.parseToJsonElement(called.bodyAsText()).jsonObject.getValue("result").jsonObject
            text = result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
        }
        return text
    }
}
