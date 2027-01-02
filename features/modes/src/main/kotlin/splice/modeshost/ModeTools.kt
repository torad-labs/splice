// NEW: the door modes as the harness's agent-tool port, at one head (modes/README.md; docs/specs/harness.md, decision
// 12, Modes): each mode on for the session's head and caller offers its tools, named mcp__<server>__<tool>, and its
// prompt, and a call of one of its tools is answered by the mode's handler, with the session and the mode's store.
package splice.modeshost

import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonObject
import splice.core.capability.ToolLimits
import splice.harness.agent.AgentOffer
import splice.harness.agent.AgentOfferedTool
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.harness.agent.AgentToolPort
import splice.modes.api.FoundMode
import splice.modes.api.ModeKind

/** Head [head]'s door modes, read from [modes] on every request, so a switch reaches the next one. */
public class ModeTools(
    private val modes: DaemonModes,
    private val head: String,
    private val generation: List<FoundMode>? = null,
) : AgentToolPort {
    override suspend fun offer(session: AgentSession): AgentOffer {
        val caller = ModeSessions.caller(session.caller) ?: return AgentOffer()
        val on = modes.offered(head, caller)
        val source = ModeTools(modes, head, on)
        val tools = on.flatMap { mode ->
            // a mode's limits are its table's, in splice.toml, read on every request as its switch is
            val limits = modes.settings[mode.name]?.limits ?: ToolLimits()
            mode.tools.map {
                val label = "${mode.name}: ${it.name}"
                AgentOfferedTool(it.offeredAs, it.description, it.schema, label, source, limits = limits)
            }
        }
        val local = modes.projects?.offer(session, head, modes) ?: AgentOffer()
        val names = tools.mapTo(mutableSetOf()) { it.name }
        val prompts = on.mapNotNull { it.prompt } + local.prompts
        return AgentOffer(tools + local.tools.filterNot { it.name in names }, prompts)
    }

    override suspend fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer {
        val mode = (generation ?: modes.catalog.modes).firstOrNull { found ->
            found.manifest.kind == ModeKind.DOOR && found.tools.any { it.offeredAs == tool }
        } ?: return AgentToolAnswer("splice has no mode tool $tool", error = true)
        val name = mode.tools.first { it.offeredAs == tool }.name
        // A mode's handler is the mode's own code and may block: a call that passed its time limit is cancelled, and
        // the cancellation reaches a blocked handler as an interrupt, so the thread it holds comes back.
        return runInterruptible { ModeSessions.answer(mode, name, input, session, modes.store(mode.name)) }
    }
}
