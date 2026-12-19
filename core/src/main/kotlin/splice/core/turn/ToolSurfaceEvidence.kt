package splice.core.turn

import kotlinx.serialization.json.JsonObject

public data class ToolSurfaceTurnMetrics(
    public val policyDigest: String,
    public val declaredToolsCount: Int,
    public val filteredToolsCount: Int,
)

/** A turn may be policy-bound without being observed. No tool name or payload crosses this port. */
public interface ToolSurfaceEventSink {
    public fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {}
    public fun onDisallowedToolCall(mode: DisallowedToolCallMode) {}
}

public data class ActiveToolSurface(
    public val policy: ToolSurfaceRules,
    public val policyDigest: String,
    public val events: ToolSurfaceEventSink? = null,
) {
    public fun shapeAnthropicRequest(raw: JsonObject): ToolShapeOutcome =
        reported(ToolSurfaceRequestShaper.shapeAnthropicRequest(raw, policy))

    public fun shapeOpenAiChatRequest(raw: JsonObject): ToolShapeOutcome =
        reported(ToolSurfaceRequestShaper.shapeOpenAiChatRequest(raw, policy))

    private fun reported(result: ToolShapeOutcome): ToolShapeOutcome {
        events?.onToolSurfaceApplied(
            ToolSurfaceTurnMetrics(policyDigest, result.declaredToolsCount, result.filteredToolsCount),
        )
        return result
    }
}

/** Resolve from the authenticated session binding, never an optional correlation proof. */
public interface ToolSurfacePolicyResolver {
    public fun resolve(sessionId: String): ActiveToolSurface?
    public fun resolve(sessionId: String, launchOwner: String?): ActiveToolSurface? = resolve(sessionId)
    public fun resolveNative(
        sessionId: String,
        launchOwner: String,
        keyId: String,
        person: String,
        command: String,
    ): ActiveToolSurface?
}

/** Fans tool-surface events out to a policy's own sink and one turn's observer without losing either. */
public class ToolSurfaceEventTee(
    private val existing: ToolSurfaceEventSink?,
    private val turn: ToolSurfaceEventSink?,
) : ToolSurfaceEventSink {
    override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
        existing?.onToolSurfaceApplied(metrics)
        if (turn !== existing) turn?.onToolSurfaceApplied(metrics)
    }

    override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
        existing?.onDisallowedToolCall(mode)
        if (turn !== existing) turn?.onDisallowedToolCall(mode)
    }
}
