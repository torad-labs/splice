// NEW: 0.8.0. What counts as one part of splice.toml, by its path alone, and what a person calls it. ConfigParts finds
// and cuts the statements.
package splice.topology

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.capability.CapabilityToml
import splice.core.topology.toml.TomlEntry
import splice.core.topology.toml.TomlKind

/** One piece of the file: every statement at or under [path], and those of the keys that go with it ([also]). */
internal class ConfigPiece(val path: List<String>, val setting: Boolean, val also: List<List<String>> = emptyList()) {
    fun covers(entry: TomlEntry): Boolean = entry.path.take(path.size) == path || entry.path in also

    /** Whether [entry] opens a table this piece sits in. */
    fun holds(entry: TomlEntry): Boolean = entry.kind == TomlKind.TABLE && path.take(entry.path.size) == entry.path
}

internal class ConfigPieces {
    /** Every part a statement at [path] is in, the whole one first. */
    fun of(path: List<String>): List<ConfigPiece> = listOfNotNull(whole(path), within(path))

    /** The part that goes off whole, which a statement at [path] is in. */
    fun whole(path: List<String>): ConfigPiece? {
        val depth = WHOLE_DEPTHS[path.take(2).joinToString(".")] ?: WHOLE_DEPTHS[path.first()]
        return depth?.takeIf { path.size >= it }?.let { ConfigPiece(path.take(it), setting = false) }
    }

    /** What goes off inside a part that stays on. */
    private fun within(path: List<String>): ConfigPiece? = when (path.first()) {
        in SETTING_TABLES -> setting(path)
        in SERVING_TABLES -> served(path)
        PROJECTS_TABLE -> path.takeIf { it.size >= PROJECT_HEAD_DEPTH }
            ?.let { ConfigPiece(it.take(PROJECT_HEAD_DEPTH), setting = false) }
        else -> null
    }

    private fun setting(path: List<String>): ConfigPiece? {
        val key = path.getOrNull(1) ?: return null
        val prompt = PROMPT_KEYS.firstOrNull { key in it }
        return if (prompt == null) {
            ConfigPiece(path.take(2), setting = true)
        } else {
            val keys = prompt.map { listOf(path.first(), it) }
            ConfigPiece(keys.first(), setting = true, keys.drop(1))
        }
    }

    /** An override, an optional value or a standing prompt of one provider or head. */
    private fun served(path: List<String>): ConfigPiece? {
        val key = path.getOrNull(2)
        val prompt = PROMPT_KEYS.firstOrNull { key in it }
        return when {
            key == OVERRIDES && path.size >= OVERRIDE_DEPTH -> ConfigPiece(path.take(OVERRIDE_DEPTH), setting = true)
            key in OPTIONAL_KEYS -> ConfigPiece(path.take(OPTIONAL_DEPTH), setting = true)
            prompt != null -> {
                val keys = prompt.map { path.take(2) + it }
                ConfigPiece(keys.first(), setting = false, keys.drop(1))
            }
            else -> null
        }
    }
}

/** What a person loses with a part and calls it by, read from the [text] of the file. */
internal class PieceNames(private val text: String) {
    /** What a person loses with a prompt, which its reason alone would not say. */
    fun lost(piece: ConfigPiece): String = when {
        piece.setting -> ""
        piece.path.last() == STRIP_KEY -> "nothing is stripped: "
        piece.path.first() == PROJECTS_TABLE || piece.path.last() == PROMPT_KEY ->
            "its extra instructions are not sent: "
        else -> ""
    }

    /** What a person starts or asks for this part by. */
    fun names(piece: ConfigPiece): Set<String> = when {
        piece.setting || piece.also.isNotEmpty() -> emptySet()
        piece.path.first() == HEADS_TABLE -> setOfNotNull(
            piece.path.last(),
            (head(piece)?.get("claude") as? JsonObject)?.let { string(it, "command") },
        )
        piece.path.first() in NAMED_TABLES || piece.path.take(2) == DOOR_COMMANDS -> setOf(piece.path.last())
        else -> emptySet()
    }

    /** The provider a head that is off runs on. */
    fun runsOn(piece: ConfigPiece): String? = head(piece)?.let { string(it, "provider") }

    /** A head's table as written, read apart from the decode, which a head that is off may not get through. */
    private fun head(piece: ConfigPiece): JsonObject? =
        if (piece.path.first() == HEADS_TABLE && piece.path.size == 2) {
            CapabilityToml.split(text, HEADS_TABLE).tables.firstOrNull { it.name == piece.path.last() }?.keys
        } else {
            null
        }

    private fun string(table: JsonObject, key: String): String? =
        (table[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

private const val PROVIDERS_TABLE = "providers"
private const val HEADS_TABLE = "heads"
private const val PROJECTS_TABLE = "projects"
private const val REMOTE_TABLE = "remote"
private const val JOIN_TABLE = "join"
internal const val SHARE_TABLE = "share"
private const val OVERRIDES = "overrides"
private const val PROMPT_KEY = "system_prompt"
private const val STRIP_KEY = "system_prompt_strip"
private val DOOR_COMMANDS = listOf("door", "commands")

/** A door command, a selector alias or a launch profile sits one table deeper. */
private const val DOOR_DEPTH = 3

/** How many segments of a path name one part that goes off whole. */
private val WHOLE_DEPTHS = mapOf(
    PROVIDERS_TABLE to 2,
    HEADS_TABLE to 2,
    REMOTE_TABLE to 2,
    JOIN_TABLE to 2,
    PROJECTS_TABLE to 2,
    "harnesses" to 2,
    "capabilities" to 2,
    "modes" to 2,
    "telemetry.operator" to 2,
    "door.commands" to DOOR_DEPTH,
    "door.selector_aliases" to DOOR_DEPTH,
    "launch.profiles" to DOOR_DEPTH,
    "compaction" to 1,
    "desktop" to 1,
    SERVER_TABLE to 1,
    SHARE_TABLE to 1,
)

/** `[projects."ROOT".heads.KEY]`: one head's prompt inside a project. */
private const val PROJECT_HEAD_DEPTH = 4

/** `providers.X.overrides.KEY` and `providers.X.KEY`. */
private const val OVERRIDE_DEPTH = 4
private const val OPTIONAL_DEPTH = 3

private val SETTING_TABLES = setOf("defaults", "daemon", "claude", "desktop")
private val SERVING_TABLES = setOf(PROVIDERS_TABLE, HEADS_TABLE)
private val NAMED_TABLES = setOf(PROVIDERS_TABLE, REMOTE_TABLE, JOIN_TABLE)

/** What a provider or head serves without, when its value cannot be used. */
private val OPTIONAL_KEYS = setOf("hourly_usd", "error_messages", "health_seconds")

/** A standing prompt and a strip list, each with the keys that mean nothing without it. */
private val PROMPT_KEYS = listOf(
    listOf(PROMPT_KEY, "system_prompt_file", "system_prompt_mode"),
    listOf(STRIP_KEY, "system_prompt_strip_file"),
)
