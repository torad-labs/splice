// NEW: per-session tool-surface policy for modes (modes/README.md, "Tool surface policy"). Splice enforces the
// returned policy generically: stripping disallowed declarations, refusing or returning tool errors for disallowed
// calls, and filtering MCP listings and calls. Events go back to the mode that supplied the policy.
package splice.modes.api

import splice.core.turn.ToolSurfaceEventSink
import splice.core.turn.ToolSurfacePolicy

/** A mode that binds tool-surface policies to sessions, launch owners, native principals or MCP requests. */
public interface ModeToolSurfaceProvider {
    /** The active surface for [request], or null when no policy binds it. Must be cheap and do no I/O. */
    public fun toolSurface(request: ModeSurfaceRequest): ModeToolSurface? = null
}

/** What splice knows about the request whose policy is resolved. [native] is set for native chat requests. */
public data class ModeSurfaceRequest(
    val sessionId: String?,
    val launchOwner: String?,
    val head: String?,
    val caller: ModeCaller?,
    val mcpServer: String?,
    val native: ModeNativePrincipal?,
    val store: ModeStore,
)

/** One resolved policy and the optional event sink for its shaping and denials. */
public data class ModeToolSurface(
    val policy: ToolSurfacePolicy,
    val events: ToolSurfaceEventSink? = null,
)
