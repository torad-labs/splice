package splice.app.gym

import io.ktor.http.Headers
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.client.AGENT_HEADER
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.client.PARENT_AGENT_HEADER
import splice.core.turn.GYM_TOOL_POLICY_DIGEST
import splice.core.turn.GymHeaders
import splice.core.turn.GymRequestObservation
import splice.core.turn.ToolSurfacePolicy
import splice.head.observe.ObservedCredentials
import splice.launch.LaunchNotice
import splice.server.caller.GymPrincipal
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

// Use a full 256 bits of fresh entropy per enrollment.
private const val PROOF_BYTES = 32

// The v1 reader joins at most this many decisions per episode.
internal const val MAX_DECISION = 4096

// Physical sends per decision in v1; provider retries are separate.
internal const val MAX_ATTEMPT = 4
private val ordinal = Regex("[1-9][0-9]{0,3}")

internal class GymGrant(
    val binding: GymEnrollment,
    val episode: GymEpisode,
) {
    val toolPolicy: ToolSurfacePolicy? = binding.toolPolicy
    val toolPolicyDigest: String? = episode.stream.toolPolicyDigest
    private val proof = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(PROOF_BYTES).also(random::nextBytes))
    private var launchOwner: String? = null
    private var launchProof: String? = null

    fun receipt(): JsonObject = buildJsonObject {
        episode.stream.fields(this)
        put("proof", proof)
        put("ingress", binding.ingress)
        put("supported", episode.reason == null)
        put("reason", episode.reason?.let(::JsonPrimitive) ?: JsonNull)
        toolPolicyDigest?.let { put(GYM_TOOL_POLICY_DIGEST, it) }
    }

    @Synchronized
    fun claim(launch: LaunchNotice, existing: String?): String? {
        if (launchOwner != null || launch.pid != binding.pid) return null
        if (!episode.accepting()) return null
        launchOwner = launch.owner
        val off = launch.settings.modsOff
        if (!off.suppresses("requesttags") && !off.suppresses("gym")) {
            launchProof = existing ?: UUID.randomUUID().toString()
        }
        return launchProof
    }

    @Synchronized
    fun messages(headers: Headers, session: String, credentials: ObservedCredentials): GymRequestObservation? {
        val expected = launchProof ?: return null
        if (binding.session != session || !credentials.provesLaunch(expected, session)) return null
        return admit(headers, launchOwner)
    }

    fun native(headers: Headers, principal: GymPrincipal): GymRequestObservation? {
        val session = headers.getAll(LocalLaunchHeaders.GYM_SESSION)?.singleOrNull()
        if (binding.principal != principal || session != binding.session) return null
        return admit(headers, binding.owner)
    }

    private fun admit(headers: Headers, owner: String?): GymRequestObservation? {
        val id = headers.getAll(GymHeaders.GYM_REQUEST_ID)?.singleOrNull().orEmpty()
        if (!gymUuid.matches(id) || !matches(headers, owner)) return null
        val decision = number(headers, GymHeaders.DECISION, MAX_DECISION)
        val attempt = number(headers, GymHeaders.CLIENT_ATTEMPT, MAX_ATTEMPT)
        if (decision == null || attempt == null) return null
        return episode.begin(GymRequest(id, decision, attempt))
    }

    private fun matches(headers: Headers, owner: String?): Boolean {
        val token = headers.getAll(GymHeaders.PROOF)?.singleOrNull() ?: return false
        return listOf(
            owner != null && headers.getAll(LAUNCH_OWNER_HEADER)?.singleOrNull() == owner,
            !headers.contains(AGENT_HEADER),
            !headers.contains(PARENT_AGENT_HEADER),
            headers.getAll(GymHeaders.RUN)?.singleOrNull() == binding.run,
            headers.getAll(GymHeaders.GYM_EPISODE_ID)?.singleOrNull() == binding.episode,
            MessageDigest.isEqual(proof.encodeToByteArray(), token.encodeToByteArray()),
        ).all { it }
    }

    private fun number(headers: Headers, name: String, max: Int): Int? =
        headers.getAll(name)?.singleOrNull()?.takeIf(ordinal::matches)?.toIntOrNull()?.takeIf { it <= max }
}

private val random = SecureRandom()
