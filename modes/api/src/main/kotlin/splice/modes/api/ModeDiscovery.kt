// NEW: the catalog's internal reading helpers: a mode's folder under splice-modes/<folder>/, its JSON files, the
// naming rules its words follow, and the findings collected while the catalog checks it (modes/README.md).
package splice.modes.api

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import splice.core.util.HandledFailures

/** A mode's folder, read through [loader]: [read] gives a file's text by its path inside the folder, or null. */
internal class ModeFolder(val name: String, private val loader: ClassLoader) {
    fun read(path: String): String? =
        loader.getResource("$MODE_RESOURCES/$name/$path")?.openStream()?.use { it.readBytes().decodeToString() }

    fun has(path: String): Boolean = loader.getResource("$MODE_RESOURCES/$name/$path") != null
}

/** Where every mode's files sit in its jar, and the index naming each mode's folder. */
internal const val MODE_RESOURCES = "splice-modes"
internal const val MODE_INDEX = "$MODE_RESOURCES/index"

/** A mode's JSON files (a tool's schema and _meta) read as JSON, or null when they are not JSON. */
internal data object ModeJson {
    fun parse(text: String): JsonElement? = try {
        Json.parseToJsonElement(text)
    } catch (failure: SerializationException) {
        HandledFailures.record("modes.api.modeJson.parse", failure)
        null
    }
}

/** The naming rules every mode's words follow (modes/README.md, "Names"). A mode's name is one word that is its
 *  folder, its Gradle id (:modes-<name>) and its package segment (splice.modes.<name>); a server and a tool are what a
 *  provider's tool name can hold, and the model sees each tool as mcp__<server>__<tool>. */
internal data object ModeNames {
    /** Anthropic's limit on a tool's name, which the offered name must keep. */
    const val MAX_OFFERED: Int = 64

    private val modeName = Regex("[a-z][a-z0-9]*")
    private val toolName = Regex("[a-z][a-z0-9_]*")

    /** Whether [name] can be a mode's name: a lowercase letter, then lowercase letters and digits. */
    fun isModeName(name: String): Boolean = modeName.matches(name)

    /** Whether [name] can be a server or a tool: a lowercase letter, then lowercase letters, digits and `_`, with no
     *  `__` in it. */
    fun isToolName(name: String): Boolean = toolName.matches(name) && "__" !in name

    /** The name the model sees a tool as. */
    fun offered(server: String, tool: String): String = "mcp__${server}__$tool"
}

/** Where a manifest's findings go, each the sentence after "mode <name>: ". */
internal fun interface ManifestFault {
    fun report(what: String)
}

/** The findings of mode [mode], in the order they were found. */
internal class ModeFaults(private val mode: String) : ManifestFault {
    private val found = mutableListOf<String>()

    val list: List<String> get() = found.toList()

    fun any(): Boolean = found.isNotEmpty()

    /** How many findings there are so far: a reader compares it before and after a part to know the part is whole. */
    val size: Int get() = found.size

    override fun report(what: String) {
        found += "mode $mode: $what"
    }
}
