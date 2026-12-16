package splice.app.gym

import io.ktor.http.Headers
import io.ktor.server.application.ApplicationCall
import splice.app.control.ConsolePorts
import splice.control.mcp.McpPolicyLookup
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.turn.GymHeaders
import splice.core.turn.GymRequestObservation
import splice.core.turn.ToolSurfacePolicyCodec
import splice.core.turn.ToolSurfacePolicyResolver
import splice.head.observe.GymDoor
import splice.launch.LaunchNotice
import splice.server.caller.GymPrincipal
import splice.server.caller.NativeGym
import splice.server.caller.NativeGymAdmission
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Observation retires; session fences and tool restrictions survive for the listener's epoch. */
internal class GymGrants(
    private val ports: ConsolePorts,
    private val policies: GymSessionPolicies = GymSessionPolicies(),
) : NativeGymAdmission, ToolSurfacePolicyResolver by policies {
    private val epoch = UUID.randomUUID().toString()
    private val active = ConcurrentHashMap<String, GymGrant>()
    private val episodes = mutableSetOf<String>()
    private val sessions = mutableSetOf<String>()
    private var stopped = false
    private val loopback = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1")

    val nativeGym: NativeGym? get() = ports.serverMode?.mode()?.nativeGym

    suspend fun enroll(binding: GymEnrollment, launcher: GymLauncher): GymGrant? {
        val reason = when (binding.ingress) {
            NATIVE -> nativeReason(binding, nativeGym)
            GYM_MESSAGES -> if (ports.modLaunches == null) "launch_unavailable" else null
            else -> "unsupported_ingress"
        }
        val digest = if (reason == null) binding.toolPolicy?.let(ToolSurfacePolicyCodec::digest) else null
        val stream = GymStream(binding.run, binding.episode, epoch, digest)
        val episode = GymEpisode(stream, launcher, binding.capacity, reason)
        return GymGrant(binding, episode).takeIf { install(it, launcher) }
    }

    private suspend fun nativeReason(binding: GymEnrollment, server: NativeGym?): String? = when {
        server == null -> "server_unavailable"
        !server.allowed(checkNotNull(binding.principal)) -> "principal_or_command_unavailable"
        !ownerMatches(binding) -> "owner_mismatch"
        else -> null
    }

    private fun ownerMatches(binding: GymEnrollment): Boolean {
        val stored = ports.modLaunches?.stored(binding.owner) ?: return true
        val optOut = stored.launch.settings.modsOff
        if (optOut.suppresses("gym") || optOut.suppresses("requesttags")) return false
        return stored.isAlive() && stored.launch.pid == binding.pid
    }

    @Synchronized
    private fun install(grant: GymGrant, launcher: GymLauncher): Boolean {
        val request = grant.binding
        if (stopped || !launcher.live()) return false
        if (!reserve(request)) return false
        val id = request.episode
        episodes.add(id)
        policies.install(grant)
        active[id] = grant
        launcher.process.onExit().thenRun { retire(id) }
        return true
    }

    private fun reserve(request: GymEnrollment): Boolean {
        if (request.episode in episodes) return false
        if (request.ingress == GYM_MESSAGES && pending(request.pid) != null) return false
        return request.session.isEmpty() || sessions.add(request.session)
    }

    private fun pending(pid: Long): GymGrant? = active.values.firstOrNull {
        it.binding.pid == pid && it.binding.ingress == GYM_MESSAGES && it.episode.reason == null
    }

    fun claim(launch: LaunchNotice, existing: String?): String? =
        launch.pid?.let(::pending)?.claim(launch, existing)

    fun attach(call: ApplicationCall) {
        if (call.request.local.remoteAddress !in loopback) return
        val headers = call.request.headers
        if (headers.contains("Forwarded") || headers.contains("X-Forwarded-For")) return
        val grant = lookup(headers) ?: return
        val record = headers.getAll(LAUNCH_OWNER_HEADER)?.singleOrNull()?.let { ports.modLaunches?.stored(it) }
        if (record?.takeIf { it.isAlive() }?.launch?.pid == grant.binding.pid) {
            GymDoor.local(call) { session, credentials -> grant.messages(headers, session, credentials) }
        }
    }

    override fun admit(call: ApplicationCall, principal: GymPrincipal): GymRequestObservation? {
        val headers = call.request.headers
        val grant = lookup(headers) ?: return null
        return if (ownerMatches(grant.binding)) grant.native(headers, principal) else null
    }

    private fun lookup(headers: Headers): GymGrant? =
        headers.getAll(GymHeaders.GYM_EPISODE_ID)?.singleOrNull()?.let(active::get)

    val mcp = McpPolicyLookup { session, owner, _ ->
        policies.mcp(session, owner)?.let { binding ->
            val episode = find(binding.episodeId)?.takeIf { it.accepting() }
            binding.surface.copy(events = episode)
        }
    }

    fun find(id: String): GymEpisode? = active[id]?.episode

    suspend fun revoke(id: String): Boolean {
        val grant = active[id] ?: return false
        grant.episode.revoke()?.await()
        active.remove(id, grant)
        return true
    }

    fun retire(id: String) {
        val grant = active[id] ?: return
        val writing = grant.episode.revoke()
        if (writing == null) {
            active.remove(id, grant)
        } else {
            writing.invokeOnCompletion { active.remove(id, grant) }
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
        active.keys.forEach(::retire)
    }
}
