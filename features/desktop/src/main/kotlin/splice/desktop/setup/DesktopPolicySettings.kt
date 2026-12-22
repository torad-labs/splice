package splice.desktop.setup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.desktop.AUTO_MODE_RULES_MAX_CHARS
import splice.client.desktop.DesktopPolicyCatalog
import splice.client.desktop.DesktopPolicyField
import splice.client.desktop.DesktopPolicyGroup
import splice.client.desktop.DesktopPolicyKind
import splice.client.desktop.GatewayModel
import splice.core.util.JsonScalars

/** A single validation pass for console edits and for values read back from disk. Only a PATCH can reset a key. */
public class DesktopPolicySettings(private val catalog: DesktopPolicyCatalog = DesktopPolicyCatalog()) {
    public data class Edits(
        public val set: Map<String, JsonElement>,
        public val reset: Set<String>,
        public val refused: Map<String, String>,
    ) {
        public val applied: Set<String> get() = set.keys + reset

        /** Only a well-formed patch containing a valid edit can succeed partially. */
        public fun refusal(): String? {
            if (set.isNotEmpty() || reset.isNotEmpty()) return null
            val first = refused.entries.firstOrNull() ?: return "name at least one policy key"
            return "${first.key}: ${first.value}"
        }

        public fun applyTo(held: JsonObject): JsonObject = JsonObject(held + set - reset)
    }

    /** Reject duplicate keys and non-JSON tokens before kotlinx can discard their spelling. */
    public fun patch(text: String): Edits? = JsonScalars.strictObjectOrNull(Json, text)?.let(::parse)

    internal fun parse(body: JsonObject): Edits {
        val kept = mutableMapOf<String, JsonElement>()
        val reset = mutableSetOf<String>()
        val refused = mutableMapOf<String, String>()
        for ((key, value) in body) {
            val field = catalog.field(key)
            when {
                key in catalog.locked -> refused[key] = "set by splice itself; the console does not change it"
                field == null -> refused[key] = "not a Desktop policy key the console sets"
                value is JsonNull -> reset += key
                else -> {
                    val why = field.kind.refusal(value)
                    if (why == null) kept[key] = field.kind.normalized(value) else refused[key] = why
                }
            }
        }
        return Edits(kept, reset, refused)
    }

    /** The policy as Settings draws it, from [layers] and the overrides file as [read] holds it. */
    public fun snapshot(
        layers: DesktopPolicyLayers,
        read: PolicyOverridesRead,
        restartRequired: Boolean,
        models: List<GatewayModel> = emptyList(),
    ): JsonObject {
        val held = (read as? PolicyOverridesRead.Held)?.values ?: JsonObject(emptyMap())
        val base = layers.base()
        val effective = layers.effective(base, held)
        val groups = DesktopPolicyGroup.entries.map { group ->
            val keys = catalog.fields.filter { it.group == group }
                .map { describe(it, Values(base[it.key], effective[it.key], held[it.key]), models) }
            buildJsonObject {
                put("id", group.wire)
                put("title", group.title)
                put("keys", JsonArray(keys))
            }
        }
        return buildJsonObject {
            put("groups", JsonArray(groups))
            put("locked", JsonArray(catalog.locked.map(::JsonPrimitive)))
            put("overrides_error", (read as? PolicyOverridesRead.Unreadable)?.why)
            put("ignored", JsonArray((read as? PolicyOverridesRead.Held)?.ignored.orEmpty().map(::JsonPrimitive)))
            put("restart_required", restartRequired)
        }
    }

    private fun describe(
        field: DesktopPolicyField,
        values: Values,
        models: List<GatewayModel>,
    ): JsonObject = buildJsonObject {
        put("key", field.key)
        put("label", field.label)
        put("description", field.description)
        put("type", field.kind.wire)
        when (val kind = field.kind) {
            is DesktopPolicyKind.Choice -> {
                put("options", JsonArray(kind.options.map(::JsonPrimitive)))
                put("aliases", JsonObject(kind.aliases.mapValues { JsonPrimitive(it.value) }))
            }
            is DesktopPolicyKind.WholeNumber -> {
                put("min", kind.min)
                put("max", kind.max)
            }
            DesktopPolicyKind.Model -> put(
                "models",
                JsonArray(
                    models.map { m ->
                        buildJsonObject {
                            put("id", m.id)
                            put("label", m.displayName)
                            put("provider", m.description)
                        }
                    },
                ),
            )
            DesktopPolicyKind.AutoModeRules -> put("max_chars", AUTO_MODE_RULES_MAX_CHARS)
            DesktopPolicyKind.Switch,
            DesktopPolicyKind.Hosts,
            DesktopPolicyKind.Marketplaces,
            DesktopPolicyKind.PluginRefs,
            DesktopPolicyKind.Import,
            -> Unit
        }
        put("default", values.default ?: JsonNull)
        put("effective", values.effective ?: JsonNull)
        put("override", values.override ?: JsonNull)
        put("overridden", values.override != null)
    }

    /** One key's value in each layer: splice's default, what Desktop is given, and the console's own. */
    private data class Values(val default: JsonElement?, val effective: JsonElement?, val override: JsonElement?)
}
