// NEW: Jan 2, 2027. One catalog: what every entry of `GET /api/mods` says, whatever kind of extension it is. Until
// now a TypeScript mod was listed there, a mode under `GET /api/modes`, and a capability only in `splice status`. The
// kinds keep their own fields; these are the ones they share, so a reader can tell them apart, say how each runs and
// find where it is declared.
package splice.mods

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The entry's name for itself among every kind: `<extension>:<name>`. Two kinds may share a name. */
internal const val EXTENSION_ID_FIELD: String = "id"

/** What kind of extension the entry is ([ExtensionKind]). */
internal const val EXTENSION_KIND_FIELD: String = "extension"

/** How the entry runs ([ExtensionRuntime]). A TypeScript mod's has been `ts` since the route was made. */
internal const val EXTENSION_RUNTIME_FIELD: String = "runtime"

/** [EXTENSION_RUNTIME_FIELD] in words, for a person. */
internal const val EXTENSION_RUNS_FIELD: String = "runs"

/** Where the entry is declared: `where`, and a `path`, a `table` of splice.toml and a `project` where it has one,
 *  with `text` saying the same in words. */
internal const val EXTENSION_DECLARED_FIELD: String = "declared"

/** What an extension is called today. */
public enum class ExtensionKind(public val wire: String) {
    /** A TypeScript mod: a folder with `.splice-mod/mod.json`. */
    MOD("mod"),

    /** A mode of kind `door` or `mcp`: built into splice.jar, or loaded from a JAR. */
    MODE("mode"),

    /** A `[capabilities.<name>]` table of splice.toml. */
    CAPABILITY("capability"),
}

/** How an extension runs. [words] completes the sentence "Runs as ...". */
public enum class ExtensionRuntime(public val wire: String, public val words: String) {
    TS("ts", "its own Bun process"),
    BUILTIN("builtin", "part of the Splice daemon, built in"),
    JAR("jar", "part of the Splice daemon, loaded from a JAR"),
    HTTP("http", "an HTTP service Splice calls"),
    MCP("mcp", "a tool of an MCP server Splice calls"),
}

/** Where a declaration is kept. */
public enum class ExtensionPlace(public val wire: String) {
    /** Copied into Splice's state by `splice mod install`. */
    INSTALLED("installed"),

    /** Read from the author's folder, after `splice mod install --link`. */
    LINKED("linked"),

    /** Dropped into the operator's mods folder. */
    MODS_FOLDER("mods-folder"),

    /** In a trusted project's `.splice/mods`. */
    PROJECT("project"),

    /** Shipped inside splice.jar. */
    SPLICE_JAR("splice.jar"),

    /** A table of splice.toml. */
    SPLICE_TOML("splice.toml"),
}

/** Where one extension is declared. [path] is the file that declares it, [table] the table of splice.toml that does,
 *  [project] the trusted folder it belongs to; [text] says it in words. */
public data class ExtensionDeclared(
    val where: ExtensionPlace,
    val text: String,
    val path: String? = null,
    val table: String? = null,
    val project: String? = null,
)

/** The fields every entry of the catalog shares. */
public class ExtensionEntry(
    private val kind: ExtensionKind,
    private val name: String,
    private val runtime: ExtensionRuntime,
    private val declared: ExtensionDeclared,
) {
    /** Writes them into [out], after the kind's own fields: a declaration cannot take their names. */
    public fun putInto(out: JsonObjectBuilder) {
        out.put(EXTENSION_ID_FIELD, "${kind.wire}:$name")
        out.put(EXTENSION_KIND_FIELD, kind.wire)
        out.put(EXTENSION_RUNTIME_FIELD, runtime.wire)
        out.put(EXTENSION_RUNS_FIELD, runtime.words)
        out.putJsonObject(EXTENSION_DECLARED_FIELD) {
            put("where", declared.where.wire)
            declared.path?.let { put("path", it) }
            declared.table?.let { put("table", it) }
            declared.project?.let { put("project", it) }
            put("text", declared.text)
        }
    }
}
