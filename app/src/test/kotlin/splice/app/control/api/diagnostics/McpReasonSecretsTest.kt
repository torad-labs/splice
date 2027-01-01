// Why a server is not shared is printed by the CLI and shown in the console, so it names a variable and never its value,
// and a server's address without its sign-in. Read over HTTP from the page's own route.
package splice.app.control.api.diagnostics

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.ControlRuntime
import splice.app.control.controlServerFor
import splice.app.control.startListening
import splice.client.mcp.McpAccessKey
import splice.control.mcp.McpHost
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path

private const val SECRET = "plumcat9"

private val SERVERS = """
    {
      "slashed": {"command":"run","env":{"TOKEN":"$SECRET/def"}},
      "flagged": {"command":"run","args":["--root"],"env":{"TOKEN":"$SECRET"}},
      "located": {"command":"run","env":{"OPTIONS":"--root=$SECRET"}},
      "parent": {"command":"run","args":[".."]},
      "bare": {"type":"http","url":"//u:$SECRET@host.example/path?k=$SECRET"},
      "odd": {"type":"http","url":"https://u:p@$SECRET@host.example/path"},
      "cut": {"type":"http","url":"https://u:$SECRET/x@host.example/path"}
    }
""".trimIndent()

class McpReasonSecretsTest {

    /** The page's row for each server of [SERVERS], read over HTTP. */
    private fun rows(tmp: Path): JsonObject {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        val global = Json.parseToJsonElement(SERVERS).jsonObject
        val accessKey = McpAccessKey(stateDir = paths.stateDir, source = mgmt::get)
        val sharing = McpSharing(true, emptySet(), "http://127.0.0.1:0/mcp/", accessKey, DirectoryProbe { false })
        val control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            runtime = ControlRuntime(mcpHost = McpHost(sharing, { global }, log = { })),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        return HttpClient(CIO).use { client ->
            try {
                runBlocking {
                    control.startListening()
                    val reply = client.get("http://127.0.0.1:${control.listeningPort}/api/mcp") {
                        header("Authorization", "Bearer ${mgmt.get()}")
                    }
                    Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("servers").jsonObject
                }
            } finally {
                control.stop()
            }
        }
    }

    @Test
    fun `a reason names the variable and the address, never a secret in them`(@TempDir tmp: Path) {
        val rows = rows(tmp)
        val reasons = rows.mapValues { (_, row) ->
            row.jsonObject["why"]?.jsonPrimitive?.content to row.jsonObject["value"]?.jsonPrimitive?.content
        }

        assertEquals(
            mapOf(
                "slashed" to ("relative_path" to "TOKEN=…"),
                "flagged" to (null to null),
                "located" to ("location_flag" to "OPTIONS=…"),
                "parent" to ("relative_path" to ".."),
                "bare" to ("transport" to "//host.example/path"),
                "odd" to ("transport" to "https://host.example/path"),
                "cut" to ("transport" to "https://…"),
            ),
            reasons,
            "a last flag with nothing after it is shared; a parent folder is each session's own",
        )
        assertFalse(rows.toString().contains(SECRET), "$rows")
    }
}
