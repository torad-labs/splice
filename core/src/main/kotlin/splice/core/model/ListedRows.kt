// NEW: 2026-12-15 — the rows a published model list holds and the names each row answers to, read one way. Moved out
// of features/models' UpstreamRosterParser so `splice add`'s models check (features/configuration, which may not
// depend on the models feature) reads a list as discovery does. It read its own way: a bare array was no list, a row's
// own `aliases` were never read (another splice machine's door lists each model's provider ID there), and a body that
// held no list read as an endpoint listing nothing, which refused every declared row as unlisted.
package splice.core.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.topology.Dialect
import splice.core.util.JsonScalars

/** The rows a published model list holds, and the names each row answers to. */
public object ListedRows {
    /** The rows under either envelope key, `{"data": [...]}` (OpenAI's shape, which Moonshot and DeepSeek also serve)
     *  or `{"models": [...]}` (the Codex backend), or [body] itself when it is a bare array, which a `models_url`
     *  pointing at a vendor's own shape can answer with; null when it is none of those. An element that is not an
     *  object stays in, as a row with no id. */
    public fun of(body: JsonElement): List<JsonObject>? {
        val array = body as? JsonArray ?: (body as? JsonObject)?.let { it["data"] ?: it["models"] } as? JsonArray
        return array?.map { it as? JsonObject ?: JsonObject(emptyMap()) }
    }

    /** The ID [row] is picked by: `id`, or the Codex backend's `slug`; null when it names neither. */
    public fun id(row: JsonObject): String? =
        (JsonScalars.str(row, "id") ?: JsonScalars.str(row, "slug"))?.takeIf(String::isNotBlank)

    /** The other names [row] says resolve to it: those under `aliases`, and when [dialect] is given, the undated
     *  name [dialect] also lists a dated snapshot ID under ([Dialect.undated]). One rule for discovery
     *  (`UpstreamRosterParser`) and `splice add` (`AddChecks`). */
    public fun aliases(row: JsonObject, dialect: Dialect? = null): List<String> {
        val listed = (row["aliases"] as? JsonArray).orEmpty().mapNotNull { JsonScalars.str(it) }
        val bare = dialect?.let { id(row)?.let(it::undated) }
        return if (bare == null || bare in listed) listed else listed + bare
    }
}
