package splice.codemode.bridge.request

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.codemode.bridge.CODE_MODE_TOOL_NAME
import splice.codemode.bridge.CODE_MODE_WAIT_TOOL_NAME
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.LEGACY_CODE_MODE_TOOL_NAME
import splice.codemode.bridge.clientscripts.CLIENT_SCRIPT_TOOL
import splice.codemode.bridge.clientscripts.ClientScriptResults
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.ToolSurfaceRules
import splice.core.wire.ToolDefinition
import splice.upstream.BuiltTurn

/** A preferred unavailable mode preserves the dialect's direct request bytes and keeps refusal handling armed. */
internal object CodeModePreparedSurface {
    private val bridgeNames = setOf(CODE_MODE_TOOL_NAME, CODE_MODE_WAIT_TOOL_NAME, LEGACY_CODE_MODE_TOOL_NAME)

    // The current bridge offers exec and wait together and still accepts its legacy spelling.
    fun permitted(policy: ToolSurfaceRules?, catalog: List<ToolDefinition>): Boolean =
        policy == null || bridgeNames.all(policy::isToolAllowed) && catalog.all { policy.isToolAllowed(it.name) }

    fun prepare(
        manager: CodexCodeModeBridge,
        body: AnthropicTurnBody,
        built: BuiltTurn,
        turn: CodexCodeModeBridge.Turn,
        disableParallel: Boolean,
        /** Present when the client runs this turn's scripts itself. */
        clientScripts: ClientScriptResults? = null,
    ): BuiltTurn {
        val active = manager.availability(turn.toolPolicy).codeMode
        val request = if (active) {
            // Initial declarations remain historical. Current nested membership is enforced by turn.tools.
            val surface = manager.injectTool(
                built.requestBody,
                body.typed.tools.map { it.name }.toSet() - CLIENT_SCRIPT_TOOL,
                turn.toolPolicy,
            )
            val choice = JsonPrimitive(if (body.typed.toolChoice?.type == "any") "required" else "auto")
            val instructed =
                CodexCodeModeInstructions.append(JsonObject(surface + ("tool_choice" to choice)), disableParallel)
            manager.restoreClientScripts(instructed)
        } else {
            built.requestBody
        }
        return built.copy(
            meta = built.meta.copy(tools = built.meta.tools.copy(codeMode = active)),
            requestBody = request,
            roundInterceptor = clientScripts?.takeIf { active }?.let { manager.clientInterceptor(turn, it) }
                ?: manager.interceptor(turn = turn, disableParallel = disableParallel),
        )
    }
}
