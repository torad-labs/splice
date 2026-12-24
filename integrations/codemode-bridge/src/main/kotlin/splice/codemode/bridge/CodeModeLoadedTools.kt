// NEW (Oct 25, 2026): the client tools a code-mode cell's search loaded in the middle of a conversation.
// exec's manual leaves them out, as the turns before the load did, so the request's first item keeps its bytes and the
// provider's prompt cache keeps the conversation: on Oct 25 loading Monitor grew the manual from 42251 to
// 49555 characters, and the turn read 0 cached tokens right after a 99% hit. The search's own result describes them
// instead, which the conversation only ever appends to.
package splice.codemode.bridge

import splice.core.parse.AnthropicTurnBody
import splice.core.wire.ToolDefinition
import splice.core.wire.ToolResultBlock
import splice.core.wire.UnknownBlock
import splice.dialect.responses.request.ResponsesDynamicToolChanges
import splice.upstream.codemode.CodeModeFoundTool
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeToolDefinitions
import java.util.IdentityHashMap

/** Current native catalog descriptions and the original schema at each historical source load. */
internal class CodeModeLoadedTools(
    body: AnthropicTurnBody,
    private val availability: ResponsesDynamicToolChanges.Availability =
        ResponsesDynamicToolChanges.availability(body.typed),
) {
    /** Repeated identical references retain their own schema instead of reading the latest revision. */
    private val loaded: Map<UnknownBlock, CodeModeFoundTool> =
        IdentityHashMap<UnknownBlock, CodeModeFoundTool>().apply {
            val unscripted = UnscriptedTools()
            availability.loadedDefinitions.forEach { (reference, tool) ->
                put(reference, unscripted.found(tool.name) ?: CodeModeFoundTool(tool.name, described(tool)))
            }
        }

    /** V4-388: `ALL_TOOLS` descriptions include the declaration even for tools omitted from the manual. */
    fun descriptions(): Map<String, String> = availability.currentCatalog.associate { it.name to described(it) }

    /** V4-388: [tool]'s description and TypeScript declaration as the cell's `ALL_TOOLS` carries them. */
    fun described(tool: ToolDefinition): String = CodeModeManual.augmented(
        CodeModeManual.NestedTool(
            tool.name,
            tool.description.orEmpty(),
            CodeModeToolDefinitions.parameters(tool.inputSchema ?: CodeModeToolDefinitions.emptyInputSchema),
        ),
    )

    /** The tool a reference loaded, when it has a real definition at its source boundary. */
    fun tool(part: UnknownBlock): CodeModeFoundTool? = loaded[part]

    /** The tools each of [results] loaded, by that result's id. */
    fun byResult(results: List<ToolResultBlock>): Map<String, List<CodeModeFoundTool>> = results.associate { result ->
        result.toolUseId to result.content.filterIsInstance<UnknownBlock>().mapNotNull(::tool)
    }
}
