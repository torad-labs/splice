package splice.head.wire.direct

import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.head.surface.ToolSurfaceGuardSink
import splice.upstream.sse.WireSink

/** Terminal outcome of a turn driven directly into a [WireSink]. */
public data class DirectTurnOutcome(
    val hasToolUse: Boolean = false,
    val incomplete: Boolean = false,
    val usage: Usage = Usage(reported = UsageField.entries.toSet()),
    val error: FailureCause? = null,
)

/** One turn driver emitting blocks into [sink] and returning its terminal outcome. */
public fun interface DirectTurnDrive {
    public suspend operator fun invoke(sink: WireSink): DirectTurnOutcome
}

/** Direct providers do not run HTTP rounds. Withhold rejected blocks at the same wire boundary and
 *  surface recoverable errors as text, never a tool id or a spurious tool-use stop. */
internal class GuardedDrive(
    private val surface: ActiveToolSurface,
    private val drive: DirectTurnDrive,
) : DirectTurnDrive {
    override suspend fun invoke(sink: WireSink): DirectTurnOutcome {
        val guard = ToolSurfaceGuardSink(sink, surface)
        val outcome = drive(guard)
        val hidden = guard.calls.hidden.values
        return when {
            hidden.isEmpty() || outcome.error != null -> outcome
            outcome.incomplete || surface.policy.disallowedCallMode == DisallowedToolCallMode.REFUSE -> {
                val reason = Decline.ToolPolicyDisallowed(hidden.first().detail)
                outcome.copy(error = FailureCause.Splice.Declined(reason))
            }
            else -> {
                sink.addTextBlock(hidden.joinToString("\n") { "[tool_policy_error] ${it.detail}" })
                outcome.copy(hasToolUse = guard.calls.visibleTool)
            }
        }
    }
}
