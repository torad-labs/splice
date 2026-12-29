package splice.codemode.bridge.stream.native

import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.ToolQuery
import splice.upstream.codemode.CodeModeFoundTool

/** What a script searched for, how many matches it wants, and the [known] ones: as Codex's index ranks them, and after
 *  those the tools the query names that the index missed. */
internal class CodeModeSearchMatches(
    private val query: ToolQuery,
    private val limit: Int,
    private val known: List<CodeModeFoundTool>,
) {
    /** The same search as the client's own tool takes it. */
    fun forClient(): JsonObject = query.forClient(limit)

    /** The best of the known matches and of those only the client [found]: the closest to the query first, and among
     *  equals one from each side in turn, so that neither hides the other's. */
    fun with(found: List<CodeModeFoundTool>): List<CodeModeFoundTool> {
        val names = known.mapTo(HashSet()) { it.identifier }
        val sides = listOf(known, found.filter { it.identifier !in names }).map { it.groupBy(query::closeness) }
        return ToolQuery.Closeness.entries.flatMap { closeness ->
            val equals = sides.map { it[closeness].orEmpty() }
            (0 until equals.maxOf { it.size }).flatMap { place -> equals.mapNotNull { it.getOrNull(place) } }
        }.take(limit)
    }
}
