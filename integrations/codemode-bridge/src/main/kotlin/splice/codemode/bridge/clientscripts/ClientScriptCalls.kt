// The client's own script tool: Claude Code runs a whole GPT script as one tool call, and a mod Splice loads into the
// session (features/desktop, client-scripts) runs the script's tool calls beside it. Splice still owns the engine.
package splice.codemode.bridge.clientscripts

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CODE_MODE_CLIENT_ID_PREFIX
import splice.codemode.bridge.CODE_MODE_TOOL_NAME
import splice.codemode.bridge.CODE_MODE_WAIT_TOOL_NAME
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.GatewayCustomCall
import splice.core.util.JsonScalars
import splice.core.wire.ANTHROPIC_ASSISTANT_ROLE
import splice.core.wire.AnthropicMessage
import splice.core.wire.ToolDefinition
import splice.core.wire.ToolResultBlock
import splice.core.wire.ToolUseBlock
import splice.dialect.responses.request.ResponsesDynamicToolChanges

/** The tool the mod registers, as Claude Code names it. A client that lists it can run scripts itself. */
internal const val CLIENT_SCRIPT_TOOL: String = "mcp__splice-scripts__run"

/** One upstream call as the client carries it: the call id rides in the block's id, so the client's own history is
 *  enough to rebuild the upstream pair after a restart. */
internal class ClientScriptCalls {
    /** The client can run this turn's scripts: it lists the tool, and no script of the parked path is still in its
     *  history, whose records only that path can place. */
    fun offered(body: AnthropicTurnBody): Boolean = listed(body) && body.typed.messages.none { message ->
        message.content.any { it is ToolUseBlock && it.id.startsWith(CODE_MODE_CLIENT_ID_PREFIX) }
    }

    fun listed(body: AnthropicTurnBody): Boolean = body.typed.tools.any { it.name == CLIENT_SCRIPT_TOOL }

    /** The scripts the client has just answered, which the model has not read yet. */
    fun unread(body: AnthropicTurnBody): List<String> =
        results(body.typed.messages.takeLastWhile { it.role != ANTHROPIC_ASSISTANT_ROLE })
            .mapNotNull { callId(it.toolUseId) }

    /** What the client's own searches for its scripts answered ([loadId]). */
    fun loads(body: AnthropicTurnBody): List<ToolResultBlock> =
        results(body.typed.messages).filter { it.toolUseId.startsWith(LOAD_PREFIX) }

    private fun results(messages: List<AnthropicMessage>): List<ToolResultBlock> =
        messages.flatMap { it.content }.filterIsInstance<ToolResultBlock>()

    /** The script tool carries the model's scripts; no script calls it, and the model never sees it. */
    fun withoutTool(tools: ResponsesDynamicToolChanges.Availability): ResponsesDynamicToolChanges.Availability =
        if (tools.knownDefinitions.none(::isScriptTool)) {
            tools
        } else {
            tools.copy(
                initiallyAvailable = tools.initiallyAvailable.filterNot(::isScriptTool),
                currentNames = tools.currentNames - CLIENT_SCRIPT_TOOL,
                knownDefinitions = tools.knownDefinitions.filterNot(::isScriptTool),
                currentDefinitions = tools.currentDefinitions.filterNot(::isScriptTool),
            )
        }

    private fun isScriptTool(tool: ToolDefinition): Boolean = tool.name == CLIENT_SCRIPT_TOOL

    fun blockId(callId: String): String = "$BLOCK_PREFIX$callId"

    fun callId(blockId: String): String? =
        blockId.takeIf { it.startsWith(BLOCK_PREFIX) }?.removePrefix(BLOCK_PREFIX)?.takeIf(String::isNotEmpty)

    /** The client's own search for the tools that [callId]'s script found. */
    fun loadId(callId: String): String = "$LOAD_PREFIX$callId"

    fun input(run: String, call: GatewayCustomCall): JsonObject = buildJsonObject {
        put(FIELD_RUN, run)
        put(if (call.name == CODE_MODE_WAIT_TOOL_NAME) FIELD_WAIT else FIELD_SOURCE, call.input)
        if (call.name !in SCRIPT_TOOLS) put(FIELD_CALLED_TOOL, call.name)
        JsonScalars.str(call.raw, FIELD_NAMESPACE)?.let { put(FIELD_NAMESPACE, it) }
    }

    /** The upstream item a client block stands for, or null when its input is not one Splice wrote. */
    fun upstream(callId: String, input: JsonObject): JsonObject? {
        val wait = JsonScalars.str(input, FIELD_WAIT)
        val source = wait ?: JsonScalars.str(input, FIELD_SOURCE) ?: return null
        return buildJsonObject {
            put("type", if (wait != null) "function_call" else "custom_tool_call")
            put("call_id", callId)
            val script = if (wait != null) CODE_MODE_WAIT_TOOL_NAME else CODE_MODE_TOOL_NAME
            put("name", JsonScalars.str(input, FIELD_CALLED_TOOL) ?: script)
            JsonScalars.str(input, FIELD_NAMESPACE)?.let { put(FIELD_NAMESPACE, it) }
            put(if (wait != null) "arguments" else "input", source)
        }
    }
}

// The block id's prefix. It differs from CODE_MODE_CLIENT_ID_PREFIX, which marks a parked script's nested call.
private const val BLOCK_PREFIX = "toolu_script_"
private const val LOAD_PREFIX = "toolu_load_"
private const val FIELD_RUN = "run"
private const val FIELD_SOURCE = "source"
private const val FIELD_WAIT = "wait"
private const val FIELD_NAMESPACE = "namespace"

// Present only when the model called a tool it was not given: the name it used.
private const val FIELD_CALLED_TOOL = "tool"
private val SCRIPT_TOOLS = setOf(CODE_MODE_TOOL_NAME, CODE_MODE_WAIT_TOOL_NAME)
