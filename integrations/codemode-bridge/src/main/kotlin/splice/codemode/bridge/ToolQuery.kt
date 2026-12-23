// A search for tools, as each side that answers it takes it: Claude Code's own search, over the tools whose schemas it
// holds back, and Splice's index of the tools it was sent.
package splice.codemode.bridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.catalog.MCP_TOOL_PREFIX
import splice.upstream.codemode.CodeModeFoundTool

/** Claude Code's own search. Its answer is what makes the client send a schema it held back. */
internal const val CLIENT_SEARCH_TOOL: String = "ToolSearch"

/** The input that search takes. */
internal class ClientSearch {
    /** For up to [limit] tools that match [query]. */
    fun matching(query: String, limit: Int): JsonObject = buildJsonObject {
        put("query", query)
        put("max_results", limit)
    }

    /** For the tools with these [names] and no others. */
    fun named(names: Collection<String>): JsonObject = matching(names.joinToString(",", prefix = SELECT), names.size)
}

/** A search for [text]: names of tools, or words. */
internal class ToolQuery(text: String) {
    private val client = ClientSearch()
    private val listed = text.startsWith(SELECT, ignoreCase = true)

    /** What to look for, as it was written. */
    val written: String = if (listed) text.drop(SELECT.length) else text

    /** Each name or word in it. Of `tools.mcp__desk__report` the server and its tool are left, `desk__report`; of
     *  `mcp__desk__*`, the server. */
    private val terms = written.replace("tools.$MCP_TOOL_PREFIX", MCP_TOOL_PREFIX).split(SEPARATORS)
        .map { it.removePrefix(MCP_TOOL_PREFIX).removeSuffix(PART_BREAK) }.filter(String::isNotEmpty)
    private val names = terms.map(::key)
    private val words = terms.flatMap(::wordsOf)

    /** The input of the client's own search for this, for up to [limit] matches. The client knows full names only where
     *  they are all it is given, so one among other words is given as words. */
    fun forClient(limit: Int): JsonObject {
        val full = terms.flatMap(::fullNames)
        val several = full.size > 1 && terms.all { PART_BREAK in it }
        return if (listed || several) {
            client.named(full)
        } else {
            // A full name alone also finds the names it begins.
            client.matching(full.singleOrNull() ?: terms.joinToString(" ") { it.replace(PART_BREAK, " ") }, limit)
        }
    }

    /** How the client may write [term]: a script has `front_desk` for a server `front-desk`. */
    private fun fullNames(term: String): Collection<String> {
        if (PART_BREAK !in term) return listOf(term)
        val (server, tool) = term.split(PART_BREAK, limit = 2)
        return setOf(server, server.replace('_', '-')).map { "$MCP_TOOL_PREFIX$it$PART_BREAK$tool" }
    }

    /** How close this comes to naming [tool]. */
    fun closeness(tool: CodeModeFoundTool): Closeness {
        val name = key(tool.name.removePrefix(MCP_TOOL_PREFIX))
        val parts = name.split(PART_BREAK)
        val distinct = parts.filter { '_' in it }
        return when {
            words.isEmpty() -> Closeness.NONE
            name in names || parts.containsAll(names) -> Closeness.NAME
            distinct.isNotEmpty() && names.containsAll(parts) -> Closeness.NAME
            wordsOf(tool.name).containsAll(words) -> Closeness.WORDS
            distinct.any(names::contains) -> Closeness.PART
            else -> Closeness.NONE
        }
    }

    /** From close to far. */
    enum class Closeness {
        /** It names the tool, or its server alone. A sentence can hold a server and a tool of one word each by chance, so
         *  beside other words the two count only when one of them is several words, such as `list_peers`. */
        NAME,

        /** All its words are in the tool's name. */
        WORDS,

        /** It has a server or a tool of several words beside other things, but not both. */
        PART,

        NONE,
    }

    /** [name] as names are compared: a script writes `_` for `-`, and GPT writes either case. */
    private fun key(name: String): String = name.replace('-', '_').lowercase()

    private fun wordsOf(text: String): List<String> =
        text.split(WORD_BREAKS).filter(String::isNotEmpty).map(String::lowercase)
}

// Between the parts of an MCP tool's name: mcp__<server>__<tool>.
private const val PART_BREAK = "__"

// Before a list of names, in either case, has the client's search find those tools alone.
private const val SELECT = "select:"

// What no name can hold.
private val SEPARATORS = Regex("[^\\p{L}\\p{N}_-]+")
private val WORD_BREAKS = Regex("[_-]+|(?<=[a-z0-9])(?=[A-Z])")
