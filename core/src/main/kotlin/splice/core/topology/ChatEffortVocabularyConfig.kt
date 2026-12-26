// NEW: optional provider effort vocabulary keeps explicit client effort inside declared upstream model scope.
package splice.core.topology

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.core.topology.toml.TomlKeys

/** Optional chat effort mapping. Its absence preserves the provider's budget-derived requests. */
@Serializable
public data class ChatEffortVocabularyConfig(
    val default: String,
    val levels: Map<String, String>,
    /** Optional upstream model scope; a nonmatching model keeps the legacy budget tiers. */
    @SerialName("model_pattern") val modelPattern: String? = null,
) {
    init {
        broken(default.isBlank(), "chat_effort_vocabulary.default must not be blank")
        val normalized = normalizedLevels()
        broken(
            normalized.any { (key, value) -> key.isBlank() || value.isBlank() },
            "chat_effort_vocabulary.levels must contain nonblank effort names and values",
        )
        broken(
            normalized.size != levels.size,
            "chat_effort_vocabulary.levels contains duplicate normalized effort names",
        )
        modelPattern?.let { Regex(it) }
    }

    private fun broken(rule: Boolean, said: String) {
        if (rule) throw TopologyRuleViolation("chat_effort_vocabulary", said)
    }

    /** Canonical TOML effort names, shared by validation and production vocabulary assembly. */
    public fun normalizedLevels(): Map<String, String> {
        val keys = TomlKeys()
        return levels.mapKeys { keys.unquote(it.key).trim().lowercase() }
    }
}
