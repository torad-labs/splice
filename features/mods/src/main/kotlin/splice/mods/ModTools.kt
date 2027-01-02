// NEW: Jan 2, 2027. `tools` in mod.json lists a name, or an object that says who answers the tool and how. This is the
// one reading of both forms.
package splice.mods

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

internal const val MOD_TOOLS_FIELD: String = "tools"
internal const val MOD_ANSWERED_BY: String = "answered_by"
internal const val MOD_ANSWERED_BY_SPLICE: String = "splice"

/** The tools [manifest] declares, by who answers them. */
internal class ModTools(manifest: JsonObject) {
    private val entries = (manifest[MOD_TOOLS_FIELD] as? JsonArray).orEmpty().map { entry ->
        val tool = entry as? JsonObject
        val name = if (tool == null) JsonScalars.strIfString(entry) else JsonScalars.strIfString(tool["name"])
        name to (JsonScalars.strIfString(tool?.get(MOD_ANSWERED_BY)) == MOD_ANSWERED_BY_SPLICE)
    }

    /** The tools the harness lists and calls on the mod's MCP server; a plain name is one. */
    val harness: Set<String> = entries.filterNot { it.second }.map { it.first }.toSet()

    /** The tools Splice answers inside the turn. */
    val splice: Set<String> = entries.filter { it.second }.map { it.first }.toSet()
}
