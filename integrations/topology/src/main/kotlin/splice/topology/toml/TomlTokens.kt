package splice.topology.toml

private val TOML_ESCAPES = mapOf('\\' to '\\', '"' to '"', 'n' to '\n', 'r' to '\r', 't' to '\t')

/** A logical statement and the original lines it spans. Blank lines and comments are retained. */
public class TomlStatement internal constructor(
    public val original: String,
    public val joined: String,
    public val header: List<String>?,
    public val arrayTable: Boolean,
    column: Int,
    tokens: TomlTokens,
) {
    /** The key as a scalar, its first dotted segment, and the value's TOML spelling without the comment. */
    public val key: String?
    public val topKey: String?
    public val value: String

    init {
        val spelling = if (column > 0) original.substring(0, column).trim() else null
        key = spelling?.let(tokens::unquoteKey)
        topKey = spelling?.let { TomlLine(it).decodedPath().first() }
        value = if (key == null) "" else TomlLine(joined.substring(column + 1)).stripComment().trim()
    }
}

/** Reads string-valued sections of a client file without requiring the entire file to match splice's schema. */
public class TomlTokens {
    public fun statements(text: String): List<TomlStatement> = TomlStatements(text.lines()).statements(this)

    public fun parseStringArray(raw: String): List<String> {
        val trimmed = raw.trim()
        val valid = trimmed.startsWith("[") && trimmed.endsWith("]")
        val inner = if (valid) trimmed.substring(1, trimmed.length - 1).trim() else ""
        return if (inner.isEmpty()) {
            emptyList()
        } else {
            TomlLine(inner).splitTopLevel(',').mapNotNull { token -> parseScalarString(token.trim()) }
        }
    }

    public fun parseInlineTable(raw: String): Map<String, String> {
        val trimmed = raw.trim()
        val valid = trimmed.startsWith("{") && trimmed.endsWith("}")
        val inner = if (valid) trimmed.substring(1, trimmed.length - 1).trim() else ""
        val out = LinkedHashMap<String, String>()
        if (inner.isEmpty()) return out
        TomlLine(inner).splitTopLevel(',').forEach { pair ->
            val eq = TomlLine(pair).indexOfTopLevel('=')
            if (eq > 0) {
                val k = unquoteKey(pair.substring(0, eq).trim())
                val v = parseScalarString(pair.substring(eq + 1).trim())
                if (k.isNotEmpty() && v != null) out[k] = v
            }
        }
        return out
    }

    public fun parseScalarString(raw: String): String? = when {
        raw.length < 2 -> null
        raw.startsWith("'") && raw.endsWith("'") -> raw.substring(1, raw.length - 1)
        raw.startsWith("\"") && raw.endsWith("\"") -> unescapeBasic(raw.substring(1, raw.length - 1))
        else -> null
    }

    internal fun unquoteKey(raw: String): String = parseScalarString(raw) ?: raw

    private fun unescapeBasic(inner: String): String {
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length) {
                val next = inner[i + 1]
                sb.append(TOML_ESCAPES[next] ?: next)
                i += 2
            } else {
                sb.append(ch)
                i += 1
            }
        }
        return sb.toString()
    }
}
