package splice.head.surface

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.parse.AnthropicTurnBody
import splice.core.parse.lenientJson
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.GymRequestObservation
import splice.core.turn.ToolChanges
import splice.core.turn.ToolShapeOutcome
import splice.core.turn.ToolSurfaceEventSink
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.turn.ToolSurfaceRules
import splice.core.turn.ToolSurfaceTurnMetrics
import splice.core.util.JsonScalars
import splice.core.wire.AnthropicRequest
import splice.core.wire.ClaudeCodeToolChanges
import splice.core.wire.ToolDefinition
import splice.core.wire.UnknownBlock
import splice.head.RefusedRequest
import splice.head.turn.Preparation

/** Policy belongs to the session; Gym correlation only decides whether it also gets evidence. */
internal class SessionSurface(
    val active: ActiveToolSurface,
    private val metrics: ToolSurfaceTurnMetrics,
) {
    fun reportTo(gym: GymRequestObservation?) {
        if (gym !== active.events) gym?.onToolSurfaceApplied(metrics)
    }

    fun observedBy(gym: GymRequestObservation?): ActiveToolSurface {
        if (gym == null || gym === active.events) return active
        val existing = active.events ?: return active.copy(events = gym)
        val combined = object : ToolSurfaceEventSink {
            override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
                existing.onDisallowedToolCall(mode)
                gym.onDisallowedToolCall(mode)
            }
        }
        return active.copy(events = combined)
    }
}

internal class SessionRequest(private val resolver: ToolSurfacePolicyResolver?) {
    fun shape(body: AnthropicTurnBody, asked: RefusedRequest, header: String?): Shaping {
        val active = asked.sessionId?.let { resolver?.resolve(it) }
        val other = header?.takeUnless { it == asked.sessionId }
        if (other != null) {
            val bound = active != null || resolver?.resolve(other) != null
            if (bound) return rejected(asked, "Conflicting sessions for a tool-surface policy")
        }
        if (active == null) return Shaping.Accepted(body, null)
        return when (val shape = active.shapeAnthropicRequest(body.raw)) {
            is ToolShapeOutcome.Refused -> rejected(asked, shape.reason)
            is ToolShapeOutcome.Shaped -> {
                val counts = ToolSurfaceTurnMetrics(
                    active.policyDigest,
                    shape.declaredToolsCount,
                    shape.filteredToolsCount,
                )
                val request = SurfaceBody.declarations(shape.request, active.policy)
                val parsed = SurfaceBody.parse(request, active.policy, body.agentId)
                Shaping.Accepted(parsed, SessionSurface(active, counts))
            }
        }
    }

    private fun rejected(asked: RefusedRequest, reason: String): Shaping.Refused {
        val cause = FailureCause.Splice.Declined(Decline.ToolPolicyDisallowed(reason))
        return Shaping.Refused(Preparation.Rejected(cause, asked))
    }
}

internal sealed class Shaping {
    data class Accepted(val body: AnthropicTurnBody, val surface: SessionSurface?) : Shaping()
    data class Refused(val rejection: Preparation.Rejected) : Shaping()
}

internal object SurfaceBody {
    private const val SURFACE_CONTENT = "content"

    // A native endpoint can read tool_addition directly, without the dialect lifting it into tools.
    fun declarations(raw: JsonObject, policy: ToolSurfaceRules): JsonObject {
        val messages = raw["messages"] as? JsonArray ?: return raw
        val shaped = messages.mapNotNull { item ->
            val message = item as? JsonObject ?: return@mapNotNull item
            val blocks = message[SURFACE_CONTENT] as? JsonArray ?: return@mapNotNull item
            val kept = blocks.mapNotNull { block ->
                if (block is JsonObject) declaration(block, policy) else block
            }
            when {
                kept == blocks -> item
                kept.isEmpty() && ClaudeCodeToolChanges.carriesChanges(message) -> null
                else -> JsonObject(message + (SURFACE_CONTENT to JsonArray(kept)))
            }
        }
        return JsonObject(raw + ("messages" to JsonArray(shaped)))
    }

    private fun declaration(block: JsonObject, policy: ToolSurfaceRules): JsonObject? {
        val added = ToolChanges.decode(block) as? ToolChanges.Addition
        if (added != null && !policy.isToolAllowed(added.target.name)) return null
        val content = block[SURFACE_CONTENT] as? JsonArray
        if (content == null || JsonScalars.str(block, "type") != "tool_result") return block
        val kept = content.filterNot {
            val name = (it as? JsonObject)?.let { part -> UnknownBlock(part).loadedTool }
            name != null && !policy.isToolAllowed(name)
        }
        return if (kept.size == content.size) block else JsonObject(block + (SURFACE_CONTENT to JsonArray(kept)))
    }

    fun parse(raw: JsonObject, policy: ToolSurfaceRules?, agent: String? = null): AnthropicTurnBody {
        val typed = lenientJson.decodeFromJsonElement(AnthropicRequest.serializer(), raw)
        val bound = if (policy == null) typed else typed.copy(tools = ScopedTools(typed.tools, policy))
        return AnthropicTurnBody(raw, bound, agent)
    }

    // Provider.buildTurn takes only the Messages body, compact flag and session id. Bind the rules to its
    // typed declarations, including an empty list. Output caps and model remaps copy that list unchanged;
    // neither client JSON nor thread-local state can supply the rules.
    private class ScopedTools(
        private val tools: List<ToolDefinition>,
        rules: ToolSurfaceRules,
    ) : AbstractList<ToolDefinition>(), ToolSurfaceRules by rules {
        override val size: Int get() = tools.size
        override fun get(index: Int): ToolDefinition = tools[index]
    }
}
