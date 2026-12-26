package splice.dialect.responses.request

import splice.core.turn.ToolChanges
import splice.core.turn.ToolChanges.Definition
import splice.core.turn.ToolChanges.Reference
import splice.core.turn.ToolChanges.Target
import splice.core.wire.AnthropicRequest
import splice.core.wire.ContentBlock
import splice.core.wire.ToolDefinition
import splice.core.wire.ToolResultBlock
import splice.core.wire.ToolUseBlock
import splice.core.wire.UnknownBlock

/** Source declarations become callable only at an initial, historical-use, or explicit-addition boundary. */
internal object ResponsesSourceToolDefinitions {
    fun offered(body: AnthropicRequest): Sequence<ToolDefinition> = sequence {
        val known = body.tools.associateBy { it.name }.toMutableMap()
        yieldAll(body.tools.filterNot { it.deferLoading })
        for (message in body.messages) {
            for (block in message.content) {
                atBoundary(message.role, block, known)?.let { yield(it) }
                if (block is ToolResultBlock) {
                    block.content.asSequence()
                        .filterIsInstance<UnknownBlock>()
                        .mapNotNull { it.loadedTool }
                        .mapNotNull(known::get)
                        .forEach { tool -> yield(tool) }
                }
            }
        }
    }

    private fun atBoundary(
        role: String,
        block: ContentBlock,
        known: MutableMap<String, ToolDefinition>,
    ): ToolDefinition? = when {
        block is ToolUseBlock -> known[block.name]
        role == ResponsesContextMessage.CLIENT_ROLE &&
            block is UnknownBlock && block.type == SOURCE_TOOL_ADDITION ->
            fromAddition(block, known)?.also { known[it.name] = it }
        else -> null
    }

    /** The availability walk also resolves a removal's target, without making it callable. */
    fun fromAddition(block: UnknownBlock, known: Map<String, ToolDefinition>): ToolDefinition? =
        resolve(ToolChanges.decode(block.raw)?.target, known)

    fun resolve(target: Target?, known: Map<String, ToolDefinition>): ToolDefinition? = when (target) {
        is Reference -> known[target.name]
        is Definition -> target.inlineDefinition()
        null -> null
    }
}
