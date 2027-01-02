package splice.mods.ui

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.mods.ModNames
import splice.mods.ModTools
import splice.mods.install.ModRefusal
import splice.mods.run.ModSurface

internal const val LIST_ROWS: String = "sessions.list"
internal const val RENDER: String = "ui.render"
public const val CONSOLE: String = "console"

/** One serving generation. Capabilities describe intent; declarations and live handlers decide what works. */
public class ModApp(private val mod: ModSurface) {
    public val name: String = mod.name

    /** The name the mod writes into its rows and reads in its calls. A project package's rows are renamed to [name]
     *  on the way out and back on the way in, so the same mod in two checkouts never shares a row. */
    public val server: String get() = mod.server
    public val listsRows: Boolean = LIST_ROWS in mod.events

    public fun serves(surface: String): Boolean =
        "surfaces" !in mod.manifest || JsonPrimitive(surface) in (mod.manifest["surfaces"] as? JsonArray).orEmpty()

    public fun declaration(group: String, key: String, value: String): JsonObject? =
        (mod.manifest[group] as? JsonArray)?.filterIsInstance<JsonObject>()?.find { it[key] == JsonPrimitive(value) }

    public fun owns(id: String): Boolean = id.startsWith("$name:") && id.substringAfter(':').isNotBlank()

    private val actions by lazy { tools("app").map { JsonScalars.strIfString(it["name"]) }.toSet() }

    public fun offers(tool: String): Boolean = ModNames.isToolName(tool) && tool in actions

    /** Discovery and invocation use the same declared, answered tools for the caller's visibility. */
    public fun tools(caller: String): List<JsonObject> {
        if ("tool.call" !in mod.events) return emptyList()
        val declared = ModTools(mod.manifest).harness
        return mod.tools.filterIsInstance<JsonObject>()
            .filter { JsonScalars.strIfString(it["name"]) in declared && visible(it, caller) }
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

    public suspend fun rows(surface: String): JsonArray {
        val query = buildJsonObject {
            put("surface", surface)
            put("allRows", true)
        }
        val rows = request(LIST_ROWS, query) as? JsonArray ?: refuse("sessions.list did not return rows")
        return if (server == name) rows else JsonArray(rows.map(::outward))
    }

    /** One of this mod's row ids as the mod itself spells it. */
    public fun inward(id: String): String = if (server != name && owns(id)) "$server:" + id.substringAfter(':') else id

    private fun outward(row: JsonElement): JsonElement {
        if (row !is JsonObject || row["mod"] != JsonPrimitive(server)) return row
        fun renamed(key: String): Pair<String, JsonElement>? = JsonScalars.strIfString(row[key])
            .takeIf { it.startsWith("$server:") }?.let { key to JsonPrimitive("$name:" + it.substringAfter(':')) }
        return JsonObject(row + listOfNotNull("mod" to JsonPrimitive(name), renamed("id"), renamed("parent")))
    }

    public suspend fun request(event: String, payload: JsonObject, static: Boolean = false): JsonElement {
        if (!static && event !in mod.events) {
            refuse("no handler for $event, or none it was granted; see splice mod list")
        }
        return mod.request(event, payload)
    }

    public fun refuse(reason: String): Nothing = throw ModRefusal("Mod $name: $reason")
}
