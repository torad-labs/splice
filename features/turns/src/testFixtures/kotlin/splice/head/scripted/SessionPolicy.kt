package splice.head.scripted

import splice.core.turn.ActiveToolSurface
import splice.core.turn.ToolSurfaceEventSink
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyResolver

public class SessionPolicy(
    private val session: String,
    private val policy: ToolSurfacePolicy,
    private val events: ToolSurfaceEventSink? = null,
) : ToolSurfacePolicyResolver {
    override fun resolve(sessionId: String): ActiveToolSurface? =
        if (sessionId == session) ActiveToolSurface(policy, "session-policy", events) else null

    override fun resolveNative(
        sessionId: String,
        launchOwner: String,
        keyId: String,
        person: String,
        command: String,
    ): ActiveToolSurface? = null
}
