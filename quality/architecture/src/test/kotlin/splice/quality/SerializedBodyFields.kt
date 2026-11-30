package splice.quality

/** Explicit wire keys on properties, separate from the settings a config constructor accepts. */
internal object SerializedBodyFields {
    private val declaration = Regex(
        """^@SerialName\(\s*"([^"]+)"\s*\)\s+(?:(?:public|internal|private|protected)\s+)?""" +
            """(?:val|var)\s+(\w+)\s*:\s*([^=\n]+?)\s*=""",
    )

    data class Field(val key: String, val property: String, val type: String)

    fun after(source: String, constructor: KotlinText.Span): List<Field> {
        val body = bodyAfter(source, constructor.closerAt + 1) ?: return emptyList()
        val members = KotlinText.splitTopLevel(body, separator = '\n').map(String::trim).filter(String::isNotEmpty)
        return members.mapIndexedNotNull { index, member ->
            val match = declaration.find("$member ${members.getOrNull(index + 1).orEmpty()}")
            match?.let { Field(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
        }
    }

    private fun bodyAfter(source: String, after: Int): String? {
        val open = (after until source.length).firstOrNull { !source[it].isWhitespace() } ?: return null
        if (source[open] != '{') return null
        return KotlinText.balancedSpan(source, open, '{', '}')
            ?.let { source.substring(it.bodyStart, it.closerAt) }
    }
}
