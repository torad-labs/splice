package splice.app.mods.ui

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.mods.ModNames
import splice.app.mods.install.ModRefusal
import splice.app.mods.run.ModSurface
import splice.core.util.JsonScalars

internal const val LIST_ROWS = "sessions.list"
internal const val RENDER = "ui.render"
internal const val CONSOLE = "console"

/** One serving generation. Capabilities describe intent; declarations and live handlers decide what works. */
internal class ModApp(private val mod: ModSurface) {
    val name = mod.name
    val listsRows = LIST_ROWS in mod.events

    fun serves(surface: String): Boolean =
        "surfaces" !in mod.manifest || JsonPrimitive(surface) in (mod.manifest["surfaces"] as? JsonArray).orEmpty()

    fun declaration(group: String, key: String, value: String): JsonObject? =
        (mod.manifest[group] as? JsonArray)?.filterIsInstance<JsonObject>()?.find { it[key] == JsonPrimitive(value) }

    fun owns(id: String): Boolean = id.startsWith("$name:") && id.substringAfter(':').isNotBlank()

    private val actions by lazy { tools("app").map { JsonScalars.strIfString(it["name"]) }.toSet() }

    fun offers(tool: String): Boolean = ModNames.isToolName(tool) && tool in actions

    /** Discovery and invocation use the same declared, answered tools for the caller's visibility. */
    fun tools(caller: String): List<JsonObject> {
        if ("tool.call" !in mod.events) return emptyList()
        val declared = (mod.manifest["tools"] as? JsonArray).orEmpty().toSet()
        return mod.tools.filterIsInstance<JsonObject>().filter { it["name"] in declared && visible(it, caller) }
    }

    private fun visible(definition: JsonObject, caller: String): Boolean {
        val meta = definition["_meta"] ?: return true
        val ui = (meta as? JsonObject)?.get("ui") ?: return meta is JsonObject
        val visibility = (ui as? JsonObject)?.get("visibility")
        return when {
            ui !is JsonObject -> false
            visibility == null -> true
            else -> JsonPrimitive(caller) in (visibility as? JsonArray).orEmpty()
        }
    }

    suspend fun rows(surface: String): JsonArray {
        val query = buildJsonObject {
            put("surface", surface)
            put("allRows", true)
        }
        return request(LIST_ROWS, query) as? JsonArray ?: refuse("sessions.list did not return rows")
    }

    suspend fun request(event: String, payload: JsonObject, static: Boolean = false): JsonElement {
        if (!static && event !in mod.events) refuse("no handler for $event")
        return mod.request(event, payload)
    }

    fun refuse(reason: String): Nothing = throw ModRefusal("Mod $name: $reason")
}
