package splice.dialect.chat

import splice.core.turn.ToolChanges
import splice.core.turn.ToolChanges.Addition
import splice.core.turn.ToolChanges.Change
import splice.core.turn.ToolChanges.Removal
import splice.core.turn.ToolSurfaceRules
import splice.core.wire.AnthropicRequest
import splice.core.wire.ClaudeCodeToolChanges
import splice.core.wire.ContentBlock
import splice.core.wire.ToolDefinition
import splice.core.wire.ToolResultBlock
import splice.core.wire.UnknownBlock

/**
 * Claude Code adds a tool mid-conversation with a `tool_addition` block in a system message and removes one with a
 * `tool_removal`. No Chat Completions message carries such a block, so the request's tool list carries each change:
 * the client's tools in their order, each with the definition the conversation last gave it, then the tools the
 * conversation added, less the ones it removed. A removed tool comes back when an addition or a ToolSearch reference
 * names it again. A conversation that changes no tool lists the client's tools exactly as sent. Chat has no deferred
 * loading, so every tool the client declares stays listed, as it always has on this dialect.
 */
internal class ChatToolChanges {
    /** The tools [body]'s conversation holds at its end. */
    fun current(
        body: AnthropicRequest,
        policy: ToolSurfaceRules? = body.tools as? ToolSurfaceRules,
    ): List<ToolDefinition> {
        val walk = Walk(body.tools, policy)
        body.messages.forEach { message -> message.content.forEach { block -> walk.accept(message.role, block) } }
        return walk.tools() ?: body.tools
    }

    /** Whether [block], in a message from [role], is a tool change the tool list carries in its place, so the message
     *  leaves it out instead of saying it was omitted. */
    fun carried(role: String, block: UnknownBlock): Boolean = change(role, block)?.target != null

    private fun change(role: String, block: UnknownBlock): Change? =
        if (role == ClaudeCodeToolChanges.CHANGE_ROLE) ToolChanges.decode(block.raw) else null

    /** One walk through the conversation in order, so a later change wins over an earlier one. */
    private inner class Walk(declared: List<ToolDefinition>, private val policy: ToolSurfaceRules?) {
        private val definitions = declared.associateByTo(linkedMapOf()) { it.name }
        private val listed = declared.mapTo(linkedSetOf()) { it.name }
        private val added = linkedSetOf<String>()
        private val withdrawn = mutableSetOf<String>()
        private var changed = false

        fun accept(role: String, block: ContentBlock) {
            if (block is ToolResultBlock) {
                block.content.filterIsInstance<UnknownBlock>().mapNotNull { it.loadedTool }.forEach(::offer)
            }
            if (block is UnknownBlock) change(role, block)?.let(::applyChange)
        }

        /** The list, or null when nothing in the conversation changed it. */
        fun tools(): List<ToolDefinition>? =
            if (changed) (listed + added).filterNot { it in withdrawn }.map(definitions::getValue) else null

        private fun applyChange(change: Change) {
            val target = change.target ?: return
            if (change is Addition && policy?.isToolAllowed(target.name) == false) return
            when (change) {
                is Removal -> if (target.name in definitions && withdrawn.add(target.name)) changed = true
                is Addition -> target.inlineDefinition()?.let(::define) ?: offer(target.name)
            }
        }

        private fun define(tool: ToolDefinition) {
            definitions[tool.name] = tool
            if (tool.name !in listed) added.add(tool.name)
            withdrawn.remove(tool.name)
            changed = true
        }

        private fun offer(name: String) {
            if (policy?.isToolAllowed(name) != false && withdrawn.remove(name)) changed = true
        }
    }
}
