package splice.mods.ui

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.mods.ModRequests

/** HTTP has no session provenance. No bearer, caller claim or session hint travels to a hook. */
public class ModUiRequests(private val app: ModApp, private val owner: Boolean) {
    private val replies = ModUiReplies(app)

    public suspend fun action(call: ApplicationCall): JsonObject {
        surface(call)
        val body = ModRequests.body(call, setOf("tool", "arguments"))
        val tool = JsonScalars.strIfString(body["tool"])
        if (!app.offers(tool)) app.refuse("no app tool named $tool")
        val arguments = body["arguments"] as? JsonObject ?: app.refuse("give arguments as an object")
        val payload = buildJsonObject {
            put("caller", "app")
            put("server", app.server)
            put("tool", tool)
            put("arguments", arguments)
        }
        return replies.tool(app.request("tool.call", payload))
    }

    public suspend fun command(call: ApplicationCall): JsonObject {
        surface(call)
        val body = ModRequests.body(call, setOf("command", "args"))
        val command = JsonScalars.strIfString(body["command"])
        if (app.declaration("commands", "name", command) == null) app.refuse("undeclared command $command")
        if (ModRequests.string(body, "args") == null) app.refuse("give args as a string")
        return replies.command(app.request("command.run", body))
    }

    public suspend fun render(call: ApplicationCall): JsonObject {
        val body = ModRequests.body(call, setOf("surface", "slot", "width", "theme", "session"))
        val surface = surface(call, JsonScalars.strIfString(body["surface"]))
        if (!replies.positive(body["width"])) app.refuse("give a positive width")
        if (JsonScalars.strIfString(body["theme"]) !in setOf("dark", "light")) app.refuse("choose dark or light")
        val slot = body["slot"] as? JsonObject ?: app.refuse("give a slot")
        val static = staticSlot(slot, surface)
        val row = JsonScalars.strIfString(slot["row"]).takeIf { it.isNotEmpty() }
        val asked = if (row == null) slot else JsonObject(slot + ("row" to JsonPrimitive(app.inward(row))))
        return replies.render(app.request(RENDER, JsonObject(body - "session" + ("slot" to asked)), static))
    }

    private fun surface(call: ApplicationCall, requested: String? = null): String {
        val surface = requested ?: call.request.queryParameters["surface"] ?: CONSOLE
        val authorized = owner || surface == CONSOLE
        val available = surface.isNotBlank() && app.serves(surface)
        if (!authorized || !available) app.refuse("not available on $surface")
        return surface
    }

    /** Only a declared file is renderable without a handler. A row must come from this generation's own listing. */
    private suspend fun staticSlot(slot: JsonObject, surface: String): Boolean {
        if (slot.size != 2) app.refuse("give one slot kind and its address")
        when (JsonScalars.strIfString(slot["kind"])) {
            "page" -> {
                val page = JsonScalars.strIfString(slot["page"])
                if (app.declaration("pages", "name", page) == null) app.refuse("undeclared page $page")
            }
            "view" -> {
                val uri = JsonScalars.strIfString(slot["uri"])
                val view = app.declaration("views", "uri", uri) ?: app.refuse("undeclared view $uri")
                return "file" in view
            }
            "row" -> requireRow(surface, JsonScalars.strIfString(slot["row"]))
            else -> app.refuse("choose a page, row or view")
        }
        return false
    }

    private suspend fun requireRow(surface: String, id: String) {
        val declared = app.owns(id) && app.listsRows
        if (!declared || !ModRowReader(app).contains(surface, id)) app.refuse("unknown row $id")
    }
}
