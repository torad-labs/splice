package splice.app.mods.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.control.mcp.inprocess.InProcessMcpServer.ReadFailure
import splice.core.util.JsonScalars
import splice.modes.api.ModeCaller
import splice.mods.install.ModRefusal
import splice.mods.mcp.ModMcpSessions
import splice.mods.run.ModSurface
import splice.mods.ui.ModApp
import splice.mods.ui.ModUiReplies

// Standard resources/read carries no viewport. Use the contract's example width and light theme.
private const val MOD_MCP_VIEW_WIDTH = 720
private const val MOD_MCP_HTML = "text/html;profile=mcp-app"

/** An MCP request stays with the generation that advertised the tool or resource. No app authority on this wire. */
internal class ModMcpServer(
    private val mod: ModSurface,
    private val sessions: ModMcpSessions,
    desktop: Boolean,
) : InProcessMcpServer {
    val name = mod.name
    private val app = ModApp(mod)
    private val replies = ModUiReplies(app)
    private val layout = layout(desktop)
    private val views = (mod.manifest["views"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().filter {
        "file" in it || "ui.render" in mod.events
    }
    private val definitions = JsonArray(app.tools("model"))
    val offered = (!desktop || layout != null) && (definitions.isNotEmpty() || views.isNotEmpty())

    /** A named Desktop profile uses its own layout. A generic MCP host gets the Mod's default layout,
     * not a surface, session, theme or app identity chosen by request metadata. */
    private fun layout(desktop: Boolean): String? {
        val preferred = if (desktop) ModeCaller.DESKTOP.wire else "mcp"
        val apps = mod.manifest["surfaces"] as? JsonArray ?: return preferred
        return when {
            JsonPrimitive(preferred) in apps -> preferred
            desktop -> null
            else -> JsonScalars.str(apps.firstOrNull())
        }
    }

    override fun initializeSession(previous: String?): String = sessions.open(name)

    override fun tools(): JsonArray = definitions

    override suspend fun call(tool: String, arguments: JsonObject, session: String?): JsonObject = try {
        val payload = buildJsonObject {
            put("caller", "model")
            put("session", sessions.identity(name, session))
            put("server", mod.server)
            put("tool", tool)
            put("arguments", arguments)
        }
        replies.tool(mod.request("tool.call", payload))
    } catch (refused: ModRefusal) {
        failure(refused.message.orEmpty())
    }

    private fun failure(why: String): JsonObject = buildJsonObject {
        put("isError", true)
        put(
            "content",
            buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", why) })
            },
        )
    }

    override fun resources(): JsonArray = JsonArray(
        views.map { view ->
            buildJsonObject {
                put("uri", view.getValue("uri"))
                put("name", view.getValue("name"))
                put("mimeType", mime(view))
            }
        },
    )

    override suspend fun read(uri: String, session: String?): JsonArray? {
        val view = views.firstOrNull { it["uri"] == JsonPrimitive(uri) } ?: return null
        val html = render(uri, session)
        return buildJsonArray {
            add(
                buildJsonObject {
                    put("uri", uri)
                    put("mimeType", mime(view))
                    put("text", html)
                },
            )
        }
    }

    private suspend fun render(uri: String, session: String?): String = try {
        val request = buildJsonObject {
            put("surface", layout ?: throw ReadFailure("Mod $name declares no view surface"))
            putJsonObject("slot") {
                put("kind", "view")
                put("uri", uri)
            }
            put("width", MOD_MCP_VIEW_WIDTH)
            put("theme", "light")
            put("session", sessions.identity(name, session))
        }
        val answer = replies.render(mod.request("ui.render", request))
        JsonScalars.strIfString(answer["html"])
    } catch (refused: ModRefusal) {
        throw ReadFailure(refused.message.orEmpty(), refused)
    }

    private fun mime(view: JsonObject): String = JsonScalars.str(view, "mimeType") ?: MOD_MCP_HTML
}
