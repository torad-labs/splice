// NEW: 2026-11-20 — the model catalog: every model a signed-in, configured provider's own list publishes, once per
// provider, each with what that list says of it (its id, its name, its description, the reasoning levels it takes,
// its window). It is pure provider fact, credential-free, kept as one file in splice's state folder
// (CatalogFile, StatePaths.modelCatalogFile). Every serving and routing view (gateway discovery, the terminal's
// picker, inferenceModels, /api/models) is built from these facts elsewhere, never duplicated here.
package splice.models.catalog

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** One model as its provider publishes it. [label] keeps a meaningful provider name, or the configured label, or a
 *  readable form of [id]. Descriptions and reasoning follow the live listing and declarations. [contextWindow] is
 *  the serving ceiling (ModelServeWindows.forRow), independent of any compaction target. */
@Serializable
public data class CatalogModel(
    val provider: String,
    val id: String,
    val label: String,
    val description: String = "",
    val reasoningLevels: List<String> = emptyList(),
    val defaultReasoningLevel: String? = null,
    val reasons: Boolean = false,
    val contextWindow: Long = 0,
    @Transient val source: JsonObject? = null,
) {
    /** Discovery preserves an upstream runtime window alongside the gateway's published ceiling. */
    public val runtimeWindow: Long?
        get() = JsonScalars.long(source?.get("runtime") as? JsonObject, "max_input_tokens")
            ?: JsonScalars.long(source, "context_window")

    /** When the provider says the model came out, in Unix seconds; null when its list does not say. */
    public val created: Long?
        get() = JsonScalars.long(source, "created")
}

/** The whole catalog: one entry per (provider, id), in the order [CatalogBuild] was given the signed-in providers. */
@Serializable
public data class ProviderCatalog(
    val models: List<CatalogModel> = emptyList(),
)
