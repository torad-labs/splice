// NEW: a tool the model may call that splice answers (docs/specs/harness.md, decision 12): a capability's, one tool a
// capability, or one a source beside the capabilities offers through the agent-tool port (a mode's, many tools a
// mode). The agent's call offers, answers and keeps both through the same path.
package splice.harness.agent

import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.capability.Capability
import splice.core.capability.ToolLimits
import splice.upstream.codemode.ProcessDispatchers

internal sealed class AgentTool {
    /** The name a kept call records it by: the capability's, or the tool's offered name. */
    abstract val name: String

    /** What a turn held on it is recorded and logged as: the capability's name, or the port tool's label. */
    abstract val label: String

    /** The tool's time limit, its result's largest size and its cap on a request's rounds (decision 14). */
    abstract val limits: ToolLimits

    /** Only a source with its own handover protocol can accept a new call after retirement. */
    val acceptsAfterHandOver: Boolean get() = this is OfPort && offered.outlivesHandOver

    class OfCapability(val capability: Capability) : AgentTool() {
        override val name: String get() = capability.name
        override val label: String get() = capability.name
        override val limits: ToolLimits get() = capability.limits.tool
    }

    class OfPort(val offered: AgentOfferedTool, val port: AgentToolPort, val session: AgentSession) : AgentTool() {
        override val name: String get() = offered.name
        override val label: String get() = offered.label
        override val limits: ToolLimits get() = offered.limits

        suspend fun answer(input: JsonElement): AgentToolAnswer = withContext(ProcessDispatchers().io()) {
            val source = offered.source ?: port
            source.answer(name, input as? JsonObject ?: JsonObject(emptyMap()), session)
        }

        /** The tool as the Messages API takes it. */
        val tool: JsonObject = buildJsonObject {
            put("name", offered.name)
            put("description", offered.description)
            put("input_schema", offered.schema)
        }
    }
}
