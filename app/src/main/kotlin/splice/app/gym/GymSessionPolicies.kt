package splice.app.gym

import splice.core.turn.ActiveToolSurface
import splice.core.turn.ToolSurfacePolicyResolver
import splice.server.caller.GymPrincipal
import java.util.concurrent.ConcurrentHashMap

/** The episode index of live grants owns observation, not enforcement. Retain only the
 * session's verified binding and rules, never its proof, request queue, or launcher. */
internal class GymSessionPolicies : ToolSurfacePolicyResolver {
    private val surfacesByDigest = ConcurrentHashMap<String, ActiveToolSurface>()
    private val sessions = ConcurrentHashMap<String, Binding>()

    fun install(grant: GymGrant) {
        val policy = grant.toolPolicy ?: return
        val binding = grant.binding
        if (grant.episode.reason != null) return
        val digest = checkNotNull(grant.toolPolicyDigest)
        val active = surfacesByDigest.computeIfAbsent(digest) { ActiveToolSurface(policy, digest) }
        sessions[binding.session] = Binding(binding.principal, binding.owner, active, binding.episode)
    }

    override fun resolve(sessionId: String): ActiveToolSurface? =
        sessions[sessionId]?.takeIf { it.principal == null }?.surface

    override fun resolveNative(
        sessionId: String,
        launchOwner: String,
        keyId: String,
        person: String,
        command: String,
    ): ActiveToolSurface? {
        val binding = sessions[sessionId] ?: return null
        val principal = GymPrincipal(keyId, person, command)
        return binding.surface.takeIf { binding.principal == principal && binding.owner == launchOwner }
    }

    // MCP has no server-key principal. Native grants additionally bind their launch owner.
    fun mcp(sessionId: String?, launchOwner: String?): Binding? =
        sessionId?.let(sessions::get)?.takeIf { it.principal == null || it.owner == launchOwner }

    data class Binding(
        val principal: GymPrincipal?,
        val owner: String,
        val surface: ActiveToolSurface,
        val episodeId: String,
    )
}
