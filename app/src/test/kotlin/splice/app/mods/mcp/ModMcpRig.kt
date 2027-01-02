package splice.app.mods.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import splice.app.control.ControlAuth
import splice.app.control.McpLaunchFolders
import splice.app.control.mount.McpMount
import splice.app.modes.PersonMcpNames
import splice.app.mods.RunnerTestRig
import splice.control.mcp.McpHost
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.MCP_CALLER_HEADER
import splice.core.mcp.McpSharing
import splice.modeshost.DaemonModes
import splice.storage.config.MgmtKey
import java.nio.file.Files
import java.nio.file.Path

internal const val MOD_TEST_SCHEMA =
    """{"type":"object","oneOf":[{"required":["port"]},{"required":["dock"]}],"additionalProperties":true}"""
internal const val MOD_TEST_META =
    """{"ui":{"resourceUri":"ui://harbor/map","visibility":["model"]},"harbor/color":"blue"}"""

internal class ModMcpRig(home: Path) {
    val rig = RunnerTestRig(home)
    private val key = MgmtKey(rig.paths)
    private val guard = ControlAuth(key, log = {}).guard()
    val sharing = McpSharing(true, emptySet(), "http://127.0.0.1:1/mcp/", guard.mcpAccessKey, DirectoryProbe { false })
    var modes: DaemonModes? = null
    var caller: String? = "desktop"
    val servers = ModMcp(rig.runner, PersonMcpNames(home, rig.paths)) { modes }
    private val host = McpHost(sharing, { JsonObject(emptyMap()) }, log = {}, inProcess = servers)

    fun register(route: Route) {
        rig.mount.register(route)
        McpMount(host, guard, McpLaunchFolders(null, statePaths = rig.paths)).register(route)
    }

    suspend fun install(client: HttpClient) {
        val source = rig.fixture("harbor", hooks)
        Files.writeString(source.resolve(".splice-mod/mod.json"), manifest)
        Files.writeString(source.resolve("map.html"), "<h1>Harbor</h1>")
        val tools = Files.createDirectory(source.resolve("tools"))
        for (name in listOf("show", "close")) {
            Files.writeString(tools.resolve("$name.json"), MOD_TEST_SCHEMA)
            Files.writeString(tools.resolve("$name.md"), "Harbor: $name")
        }
        Files.writeString(tools.resolve("show.meta.json"), MOD_TEST_META)
        Files.writeString(tools.resolve("close.meta.json"), """{"ui":{"visibility":["app"]}}""")
        val row = rig.install(client, source)
        assertEquals("running", row["state"]?.jsonPrimitive?.content, row.toString())
    }

    suspend fun post(client: HttpClient, method: String, params: String, session: String?): HttpResponse =
        client.post("/mcp/harbor") {
            bearerAuth(guard.mcpAccessKey())
            caller?.let { header(MCP_CALLER_HEADER, it) }
            session?.let { header("Mcp-Session-Id", it) }
            setBody("""{"jsonrpc":"2.0","id":"tide","method":"$method","params":$params}""")
        }

    suspend fun open(client: HttpClient): String {
        val reply = post(client, "initialize", """{"protocolVersion":"2025-11-25","capabilities":{}}""", "fake")
        assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
        return checkNotNull(reply.headers["Mcp-Session-Id"])
    }

    suspend fun rpc(client: HttpClient, method: String, params: String = "{}", session: String? = null): JsonObject {
        val reply = post(client, method, params, session)
        val body = reply.bodyAsText()
        assertEquals(HttpStatusCode.OK, reply.status, body)
        val message = Json.parseToJsonElement(body).jsonObject
        assertEquals("tide", message.getValue("id").jsonPrimitive.content)
        return message
    }

    private val manifest = """
        {"name":"harbor","version":"1.0.0","description":"Harbor chart","tools":["show","close"],
         "capabilities":["answer-tools","draw-ui"],
         "views":[{"uri":"ui://harbor/map","name":"Map","file":"map.html"},
                  {"uri":"ui://harbor/live","name":"Live"},
                  {"uri":"ui://harbor/error","name":"Error"}]}
    """.trimIndent()

    private val hooks = """
        export function register(on) {
          on("tool.call", { server: "harbor", tool: "show" }, async ($, e) => {
            if (e.arguments.port === "closed") throw Error("port closed");
            const page = $.ui.respond({ text: e.arguments.port, ui: "ui://harbor/map" });
            return { ...page, structuredContent: { session: e.session, caller: e.caller }, _meta: { tide: "low" } };
          });
          on("tool.call", { server: "harbor", tool: "close" }, async () => ({ content: [] }));
          on("ui.render", { slot: "view" }, async ($, e) => {
            if (e.slot.uri !== "ui://harbor/live") throw Error("no live chart");
            return { title: "Live", html: "<p>" + e.session + "</p>" };
          });
        }
    """.trimIndent()
}
