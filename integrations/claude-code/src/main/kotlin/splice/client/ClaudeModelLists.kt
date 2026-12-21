// NEW: head-catalog (gw-check). Claude Code's ways of laying a model list in `/model` beside or in place of what its
// gateway discovery finds, as facts of its dialect: the settings keys (an allowlist and its switch, picker rows, a tier
// mapping), the variables a settings file's `env` can set (each tier's model, name and description, the small model,
// a custom option), and the cache it keeps in a Claude folder's .claude.json; where an organisation's managed settings
// live is ManagedSettings' (#791). `splice claude check` names each it finds; nothing here writes.
package splice.client

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.client.ClaudeTiers
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

public object ClaudeModelLists {
    /** The settings keys that lay a model list. */
    public val settingsKeys: List<String> =
        listOf("availableModels", "enforceAvailableModels", "modelPicker", "modelOverrides")

    /** The variables that lay a model list from a settings file's `env`. */
    public val variables: List<String> = ClaudeTiers.names.flatMap(ClaudeTiers::variables) +
        listOf(
            "ANTHROPIC_SMALL_FAST_MODEL",
            "ANTHROPIC_CUSTOM_MODEL_OPTION",
            "ANTHROPIC_CUSTOM_MODEL_OPTION_NAME",
            "ANTHROPIC_CUSTOM_MODEL_OPTION_DESCRIPTION",
        )

    /** The picker rows Claude Code caches in a Claude folder's .claude.json, as an earlier launch of a head wrote. */
    public const val STATE_CACHE: String = "additionalModelOptionsCache"

    /** The settings files of a Claude folder that can carry a list: its settings and its local settings. */
    public val settingsFiles: List<String> = listOf(Keys.SETTINGS_FILE_NAME, "settings.local.json")

    /** The lists a settings object lays: each key by name, and each variable of its `env` as `env.<name>`. */
    public fun inSettings(settings: JsonObject): List<String> {
        val env = (settings["env"] as? JsonObject)?.keys.orEmpty()
        return settingsKeys.filter { it in settings } + variables.filter { it in env }.map { "env.$it" }
    }

    /** The lists a .claude.json holds. */
    public fun inState(state: JsonObject): List<String> = listOf(STATE_CACHE).filter { it in state }

    /** [file] read as a JSON object, or null when it is absent, unreadable or not an object, as Claude Code itself
     *  reads a settings file it cannot parse: as setting nothing. */
    public fun read(file: Path): JsonObject? {
        if (!Files.exists(file)) return null
        return try {
            Json.parseToJsonElement(Files.readString(file)) as? JsonObject
        } catch (failure: IOException) {
            HandledFailures.record("claude_model_lists.read_io", failure)
            null
        } catch (failure: SerializationException) {
            HandledFailures.record("claude_model_lists.read_parse", failure)
            null
        }
    }
}
