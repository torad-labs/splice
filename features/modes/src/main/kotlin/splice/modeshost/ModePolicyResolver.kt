// NEW: modes' tool-surface policy resolution and enforcement adapter (modes/README.md, "Tool surface policy"). Asks
// every mode on for the request, in catalog order, and returns the first policy. Called per physical request; never
// cached across turns because denial counts belong to one turn.
package splice.modeshost

import splice.control.mcp.McpPolicyLookup
import splice.core.turn.ActiveToolSurface
import splice.core.turn.ToolSurfacePolicyCodec
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.util.LogSink
import splice.modes.api.FoundMode
import splice.modes.api.ModeCaller
import splice.modes.api.ModeNativePrincipal
import splice.modes.api.ModeSurfaceRequest
import splice.modes.api.ModeToolSurfaceProvider

public class ModePolicyResolver(
    private val modesNow: ModesNow,
    private val head: String? = null,
    private val caller: ModeCaller? = null,
    private val log: LogSink = LogSink {},
) : ToolSurfacePolicyResolver, McpPolicyLookup {
    /** The resolver for one head's turns, where the terminal door is the caller. */
    public fun forHead(head: String): ModePolicyResolver = ModePolicyResolver(modesNow, head, ModeCaller.DOOR, log)

    /** The resolver for Claude Desktop's own requests. */
    public fun desktop(): ModePolicyResolver = ModePolicyResolver(modesNow, null, ModeCaller.DESKTOP, log)

    override fun resolve(sessionId: String): ActiveToolSurface? = resolve(sessionId, null)

    override fun resolve(sessionId: String, launchOwner: String?): ActiveToolSurface? =
        find(Ask(sessionId, launchOwner, head, caller, null, null))

    override fun resolveNative(
        sessionId: String,
        launchOwner: String,
        keyId: String,
        person: String,
        command: String,
    ): ActiveToolSurface? = find(
        Ask(sessionId, launchOwner, head, caller, null, ModeNativePrincipal(keyId, person, command)),
    )

    override fun resolve(sessionId: String?, launchOwner: String?, head: String?): ActiveToolSurface? =
        find(Ask(sessionId, launchOwner, head ?: this.head, null, null, null))

    override fun resolve(
        sessionId: String?,
        launchOwner: String?,
        head: String?,
        server: String?,
    ): ActiveToolSurface? = find(Ask(sessionId, launchOwner, head ?: this.head, null, server, null))

    private fun find(ask: Ask): ActiveToolSurface? {
        val modes = modesNow.held() ?: return null
        return modes.catalog.modes.firstNotNullOfOrNull { mode ->
            val provider = mode.handler as? ModeToolSurfaceProvider ?: return@firstNotNullOfOrNull null
            if (!on(modes, mode, ask.head, ask.caller)) return@firstNotNullOfOrNull null
            val request = ModeSurfaceRequest(
                ask.sessionId,
                ask.launchOwner,
                ask.head,
                ask.caller,
                ask.mcpServer,
                ask.native,
                modes.store(mode.name),
            )
            val surface = when (val run = ModeFailure.run(mode.name) { provider.toolSurface(request) }) {
                is ModeRun.Done -> run.value
                is ModeRun.Threw -> {
                    log("[modes] ${run.said}\n")
                    null
                }
            } ?: return@firstNotNullOfOrNull null
            ActiveToolSurface(surface.policy, ToolSurfacePolicyCodec.digest(surface.policy), surface.events)
        }
    }

    private fun on(modes: DaemonModes, mode: FoundMode, head: String?, caller: ModeCaller?): Boolean =
        if (head != null) modes.state(mode, head, caller).on else modes.everyHead(mode, caller).on

    private data class Ask(
        val sessionId: String?,
        val launchOwner: String?,
        val head: String?,
        val caller: ModeCaller?,
        val mcpServer: String?,
        val native: ModeNativePrincipal?,
    )
}
