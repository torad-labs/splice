package splice.topology.toml

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.capability.TomlValueRead

/** Original spelling for edits; decoded path and raw value span for discovery. */
public class TomlStatement internal constructor(
    public val original: String,
    public val header: List<String>?,
    public val arrayTable: Boolean,
    column: Int,
    public val value: String,
    tokens: TomlTokens,
) {
    private val spelling = if (column > 0) original.substring(0, column).trim() else null
    public val key: String? = spelling?.let(tokens::unquoteKey)
    public val topKey: String? = spelling?.let { tokens.path(it).first() }
}

/** Reads only the relevant values, without requiring the client file to match splice's schema. */
public class TomlTokens {
    public fun statements(text: String): List<TomlStatement> = TomlStatements(text.split('\n')).statements(this)

    public fun parseStringArray(raw: String): List<String> =
        (TomlValueRead(raw).read() as? JsonArray)?.mapNotNull(::string).orEmpty()

    public fun parseInlineTable(raw: String): Map<String, String> =
        (TomlValueRead(raw).read() as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            string(v)?.let { k to it }
        }?.toMap().orEmpty()

    public fun parseScalarString(raw: String): String? = string(TomlValueRead(raw).read())

    internal fun path(raw: String): List<String> = TomlLine(raw).splitTopLevel('.').map { unquoteKey(it.trim()) }

    internal fun unquoteKey(raw: String): String = when (raw.firstOrNull()) {
        '"', '\'' -> parseScalarString(raw) ?: raw
        else -> raw
    }

    private fun string(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
}
