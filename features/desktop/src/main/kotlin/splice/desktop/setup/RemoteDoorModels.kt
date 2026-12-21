// NEW: desktop-remote-door (docs/specs/door-network.md, decision 6). Claude (Splice)'s model list (`inferenceModels`)
// while it runs on another machine's door: that door's own list (`GET /door/v1/models`, DoorCatalog's discovery shape)
// read row for row as DesktopModelSettings projects this machine's catalog, under the ids the door lists, so the names
// discovery gives match. Claude's models keep their tier and Desktop's own names; another lab's model is listed under
// its label and takes its Effort control from the newest Claude Opus that door lists (or Desktop's built-in one), up to
// the highest level it names. The model a session starts on is listed first.
package splice.desktop.setup

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.desktop.catalog.DEFAULT_EFFORT_BEHAVES_AS

internal class RemoteDoorModels {
    /** [listed], a door's `/v1/models` answer, as Desktop's model list, [first] first where the door lists it. */
    public fun models(listed: JsonObject, first: String?): JsonArray {
        val rows = (listed[DISCOVERY_ROWS] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .filter { JsonScalars.str(it, ID) != null }
        val opus = rows.firstOrNull { JsonScalars.str(it, TIER) == OPUS && flag(it, "is_family_default") }
            ?.let { JsonScalars.str(it, ID) }
        val lead = first?.let { picked -> rows.firstOrNull { JsonScalars.str(it, ID) == picked } }
        val ordered = lead?.let { listOf(it) + rows.filterNot { row -> row === it } } ?: rows
        return JsonArray(ordered.map { model(it, opus ?: DEFAULT_EFFORT_BEHAVES_AS) })
    }

    /** Whether [models] lists [id]. */
    public fun lists(models: JsonArray, id: String): Boolean =
        models.any { JsonScalars.str(it as? JsonObject, PICKER_NAME) == id }

    /** The id of the first model [models] lists, the one a session starts on; null when it lists none. */
    public fun first(models: JsonArray): String? = JsonScalars.str(models.firstOrNull() as? JsonObject, PICKER_NAME)

    private fun model(row: JsonObject, behavesAs: String): JsonObject = buildJsonObject {
        val id = checkNotNull(JsonScalars.str(row, ID))
        val tier = JsonScalars.str(row, TIER)
        put(PICKER_NAME, id)
        if (tier == null) put("labelOverride", JsonScalars.str(row, "display_name") ?: id)
        if (flag(row, "supports_1m")) put("supports1m", true)
        if (flag(row, "prefer_1m")) put("prefer1m", true)
        if (tier != null) {
            put("anthropicFamilyTier", tier)
            if (flag(row, "is_family_default")) put("isFamilyDefault", true)
        } else {
            JsonScalars.str(row, "max_effort_level")?.let { max ->
                put("behavesAs", behavesAs)
                put("maxEffort", max)
            }
        }
    }

    private fun flag(row: JsonObject, key: String): Boolean = JsonScalars.str(row, key) == "true"
}

// The discovery answer's rows, and the fields of a row this reads.
private const val DISCOVERY_ROWS = "data"
private const val ID = "id"
private const val TIER = "anthropic_family_tier"
private const val OPUS = "opus"

// What Desktop's model list names a model by.
private const val PICKER_NAME = "name"
