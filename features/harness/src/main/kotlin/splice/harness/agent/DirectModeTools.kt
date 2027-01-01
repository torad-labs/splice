package splice.harness.agent

import kotlinx.serialization.json.JsonObject
import splice.core.turn.DESKTOP_DOOR
import splice.core.turn.ToolSurfaceRules
import splice.harness.hook.HookRuns
import splice.head.wire.direct.DirectAnswer
import splice.head.wire.direct.DirectModes
import splice.head.wire.direct.DirectOffer
import splice.head.wire.direct.DirectTool

/** ACP owns history and continuation. Only the door offer, request hooks and local calls belong here. */
internal class DirectModeTools(
    private val head: String,
    private val port: AgentToolPort,
    private val hooks: HookRuns,
    private val bounds: ToolBounds,
) : DirectModes {
    private val wire = AgentWire()
    private val system = AgentSystem()

    override suspend fun offer(
        session: String,
        model: String,
        body: JsonObject,
        policy: ToolSurfaceRules?,
    ): DirectOffer {
        val owner = AgentSession(session, null, head, model, DESKTOP_DOOR)
        val offer = port.offer(owner)
        val clients = wire.toolNames(body)
        val local = offer.tools.filter { it.name !in clients && policy?.isToolAllowed(it.name) != false }
            .distinctBy { it.name }.map { AgentTool.OfPort(it, port, owner) }
        val sending = system.placed(wire.withTools(body, local.map { it.tool }), offer.prompts)
        val hooked = hooks.request(owner, body, sending, null)
        if (hooked.refusal != null) return DirectOffer.Refused("${hooked.refusedBy}: ${hooked.refusal}")
        val request = hooked.body ?: sending
        val visible = wire.toolNames(request)
        val tools = local.filter { it.name in visible }.associate { tool ->
            tool.name to DirectTool { input -> answer(tool, input, policy) }
        }
        return DirectOffer.Ready(request, tools)
    }

    private suspend fun answer(tool: AgentTool.OfPort, input: JsonObject, policy: ToolSurfaceRules?): DirectAnswer {
        if (policy?.isToolAllowed(tool.name) == false) return DirectAnswer("Tool disallowed by session policy", true)
        val effective = when (val before = hooks.phaseTwo.beforeToolCall(tool.session, tool.name, input)) {
            is HookRuns.ToolBefore.Refused -> return DirectAnswer(before.reason, true)
            is HookRuns.ToolBefore.Go -> before.input
        }
        val raw = bounds.answer(tool, effective)
        val after = hooks.phaseTwo.afterToolCall(tool.session, tool.name, effective, raw.text, raw.error)
        return when (after) {
            is HookRuns.ToolAfter.Refused -> DirectAnswer(bounds.cut(tool, after.reason), true)
            is HookRuns.ToolAfter.Go -> {
                val whole = bounds.cut(tool, after.text)
                val text = policy?.resultCompactor?.compact(whole, policy)?.text ?: whole
                DirectAnswer(text, raw.error && !after.replaced)
            }
        }
    }
}
