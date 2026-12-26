package splice.desktop.catalog

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.models.AnthropicTiers

/** The catalog projection Desktop needs for its effort control, under the same ids as gateway discovery. */
internal class DesktopModelSettings(private val tiers: AnthropicTiers, private val newest: Map<String, String>) {
    public fun models(models: List<ServedModel>): JsonArray = JsonArray(models.map(::model))

    private fun model(model: ServedModel): JsonObject = buildJsonObject {
        put("name", model.desktopId)
        if (model.claude == null) put("labelOverride", model.fact.label)
        if (model.supports1m) put("supports1m", true)
        if (model.prefer1m) put("prefer1m", true)
        tier(this, model)
        effort(this, model)
    }

    private fun tier(into: JsonObjectBuilder, model: ServedModel) {
        model.claude?.let(tiers::tierOf)?.let { tier ->
            into.put("anthropicFamilyTier", tier)
            if (newest[tier] == model.claude) into.put("isFamilyDefault", true)
        }
    }

    private fun effort(into: JsonObjectBuilder, model: ServedModel) {
        if (model.claude != null) return
        val max = DesktopEffort.max(model) ?: return
        into.put("behavesAs", newest["opus"] ?: DEFAULT_EFFORT_BEHAVES_AS)
        into.put("maxEffort", max)
    }
}

// Built-in Claude model Desktop knows with the full low..max effort ladder, used when no Claude Opus is served.
internal const val DEFAULT_EFFORT_BEHAVES_AS: String = "claude-opus-4-8"
