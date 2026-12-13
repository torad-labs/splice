package splice.configuration.knobs

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.config.Knob
import splice.core.config.KnobSource
import splice.core.config.KnobWords
import splice.core.config.SpliceConfig

/** Values are already redacted. The winning layer comes from the same snapshot, never a second config read. */
internal class KnobViews(private val config: SpliceConfig) {
    fun of(effective: JsonObject): JsonObject = buildJsonObject {
        Knob.entries.forEach { knob ->
            putJsonObject(knob.key) {
                put("value", effective[knob.key] ?: JsonNull)
                val source = config.source(knob)
                // Preserve the legacy scope matching layers.perHead, including inherited provider overrides.
                put("scope", if (source == KnobSource.PROVIDER) "head" else source.name.lowercase())
                put("source", source.name.lowercase())
                config.environmentName(knob)?.let { put("env_name", it) }
                putJsonArray("env_names") { knob.envNames.forEach { add(it) } }
                put("disposition", knob.disposition)
                shape(this, knob)
                scope(this, knob)
            }
        }
    }

    private fun shape(out: JsonObjectBuilder, knob: Knob) {
        out.put("kind", knob.kind.name.lowercase())
        config.minimum(knob)?.let { out.put("min", it) }
        knob.maximum?.let { out.put("max", it) }
        KnobWords.of(knob)?.let { words -> out.putJsonArray("words") { words.forEach { add(it) } } }
    }

    /** The legal TOML layers differ from where a command edit is written (and from global editability). */
    private fun scope(out: JsonObjectBuilder, knob: Knob) {
        out.put("per_provider", knob.scope.provider && !knob.pinned)
        out.put("per_head", knob.scope.head && !knob.pinned)
        out.put("per_command", knob.commandTarget != null)
        out.put("command_target", knob.commandTarget?.name?.lowercase())
        knob.legacyOwner?.let { out.put("legacy_owner", it.name.lowercase()) }
        val reason = when {
            knob.pinned -> "pinned false by project rule; not configurable"
            knob.headOnly ->
                "Set per route in splice.toml, under [providers.<key>.overrides] or [heads.<key>.overrides]"
            else -> null
        }
        out.put("editable", reason == null)
        if (reason == null) return
        out.put("read_only_reason", reason)
        out.put("read_only", if (knob.pinned) "pinned" else "per_command")
    }
}
