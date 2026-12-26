// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md, "What agy offers"). The models `agy acp` offers an
// account, read from its answer to `session/new`: the `model` option names each base model, the `thought_level` option
// names the levels a turn can ask, and `models.availableModels` lists each model once per level it takes (its id plus
// a level suffix, `gemini-4-neon-high`), so a model's levels are the suffixes listed for it. A model listed with no
// suffix (Orchestrator, GPT-OSS) takes none.
package splice.provider.antigravity

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.model.ModelCatalog
import splice.core.util.JsonScalars

/** One model agy offers: its id, its name, optional description, reasoning levels and starting level. */
@Serializable
public data class AgyModel(
    val id: String,
    val label: String,
    val efforts: List<String>,
    val defaultEffort: String?,
    val description: String = "",
)

/** What agy offers this account: its models, the context window it gives every one of them, and the model a new
 *  session starts on. */
@Serializable
public data class AgyRoster(val models: List<AgyModel>, val contextWindow: Long, val current: String?) {
    /** Apply the same selector and window rules to a live answer and a saved one. */
    public fun catalog(): ModelCatalog? = if (contextWindow > 0) AntigravityCatalog().of(this) else null
}

/** Reads an [AgyRoster] out of agy's answer to `session/new`. */
internal class AgyRosterReader {
    /** The roster [session] (the `session/new` result) offers, each model given [contextWindow]. */
    fun of(session: JsonObject, contextWindow: Long): AgyRoster {
        val options = (session["configOptions"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val model = options.firstOrNull { JsonScalars.str(it, "id") == MODEL_OPTION }
        val thought = options.firstOrNull { JsonScalars.str(it, "id") == THOUGHT_OPTION }
        val levels = valuesOf(thought).map { it.value }
        val availableObjects = ((session["models"] as? JsonObject)?.get("availableModels") as? JsonArray)
            .orEmpty()
            .mapNotNull { it as? JsonObject }
        val listed = availableObjects.mapNotNull { JsonScalars.str(it, "modelId") }.toSet()
        val availableDescriptions = descriptionsByModelId(availableObjects)
        val startsAt = JsonScalars.str(thought, "currentValue")
        val models = valuesOf(model).map { entry ->
            val efforts = levels.filter { "${entry.value}-$it" in listed }
            val description = entry.description.ifBlank {
                availableDescriptionFor(entry.value, efforts, availableDescriptions)
            }
            AgyModel(entry.value, entry.name, efforts, startsAt?.takeIf { it in efforts }, description)
        }
        return AgyRoster(models, contextWindow, JsonScalars.str(model, "currentValue"))
    }

    private fun descriptionsByModelId(available: List<JsonObject>): Map<String, String> =
        available.mapNotNull { row ->
            val id = JsonScalars.str(row, "modelId")
            val desc = JsonScalars.str(row, "description")?.trim()?.takeIf { it.isNotEmpty() }
            if (id != null && desc != null) id to desc else null
        }.toMap()

    private fun availableDescriptionFor(
        id: String,
        efforts: List<String>,
        descriptions: Map<String, String>,
    ): String = descriptions[id]
        ?: efforts.firstNotNullOfOrNull { level -> descriptions["$id-$level"] }
        ?: ""

    /** [option]'s values, each with its name and optional wire description. */
    private fun valuesOf(option: JsonObject?): List<OptionValue> =
        (option?.get("options") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { value ->
            JsonScalars.str(value, "value")?.let { id ->
                OptionValue(
                    value = id,
                    name = JsonScalars.str(value, "name") ?: id,
                    description = JsonScalars.str(value, "description")?.trim().orEmpty(),
                )
            }
        }
}

private data class OptionValue(
    val value: String,
    val name: String,
    val description: String,
)

internal const val MODEL_OPTION: String = "model"
internal const val THOUGHT_OPTION: String = "thought_level"
