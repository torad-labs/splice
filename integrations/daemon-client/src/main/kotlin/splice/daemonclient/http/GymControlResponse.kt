package splice.daemonclient.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.turn.GYM_EPISODE_FIELD
import splice.core.turn.GYM_SCHEMA
import splice.core.turn.GYM_TOOL_POLICY
import splice.core.turn.GYM_TOOL_POLICY_DIGEST
import splice.core.turn.ToolSurfacePolicyCodec
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.net.HttpURLConnection
import java.nio.charset.CharacterCodingException

private const val GYM_COMMAND = "command"
private const val INGRESS = "ingress"
private const val GYM_REASON = "reason"

internal object GymControlWire {
    // The daemon accepts only lowercase RFC 4122 version 4 IDs, including in path segments.
    val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    val receiptFields = setOf(
        "schema",
        "run_id",
        GYM_EPISODE_FIELD,
        "producer_epoch",
        "proof",
        INGRESS,
        "supported",
        GYM_REASON,
    )
    val mutationFields = setOf(GYM_EPISODE_FIELD, "status")
    val code = Regex("[a-z][a-z0-9_]{0,63}")
    val proof = Regex("[A-Za-z0-9_-]+")

    fun episode(id: String): String {
        require(uuid.matches(id)) { "Expected a canonical Gym episode UUID" }
        return "/episodes/$id"
    }

    fun enrollment(request: GymEnrollRequest): JsonObject = buildJsonObject {
        put("run_id", request.identity.runId)
        put(GYM_EPISODE_FIELD, request.identity.episodeId)
        put("launcher_pid", request.launcherPid)
        put(INGRESS, request.ingress)
        put("session_id", request.identity.sessionId)
        put("launch_owner", request.identity.launchOwner)
        put("key_id", request.principal.keyId)
        put("person", request.principal.person)
        put(GYM_COMMAND, request.principal.command)
        put("queue_capacity", request.queueCapacity)
        request.toolPolicy?.let { put(GYM_TOOL_POLICY, ToolSurfacePolicyCodec.toJsonObject(it)) }
    }

    fun parse(bytes: ByteArray): JsonObject? = try {
        JsonScalars.strictObjectOrNull(Json, bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (invalid: CharacterCodingException) {
        HandledFailures.record("gym.control.invalid_encoding", invalid)
        null
    }
}

/** Read only typed, expected fields. Neither arbitrary error text nor a reflected credential is a diagnosis. */
internal class GymControlResponse(
    private val status: Int,
    private val body: JsonObject?,
    private val mgmtKey: String,
    private val nativeKey: String?,
) {
    fun code(): String? = text("error")?.takeIf(GymControlWire.code::matches)

    fun verification(command: String): GymKeyVerifyReply {
        if (status != HttpURLConnection.HTTP_OK) return GymKeyVerifyReply.HttpError(status, code())
        val reply = when (flag("eligible")) {
            true -> eligible(command)
            false -> reason()?.let { GymKeyVerifyReply.Refused(it) }
            null -> null
        }
        return reply ?: GymKeyVerifyReply.TransportFailure("Invalid Gym key verification reply")
    }

    private fun eligible(command: String): GymKeyVerifyReply.Eligible? {
        val id = text("key_id")
        val person = text("person")
        if (text(GYM_COMMAND) != command) return null
        if (id == null || person == null) return null
        return GymKeyVerifyReply.Eligible(id, person, command)
    }

    fun enrollment(request: GymEnrollRequest): GymEnrollReply = when (status) {
        HttpURLConnection.HTTP_CREATED -> receipt(request)?.let { GymEnrollReply.Enrolled(it) }
            ?: GymEnrollReply.Malformed("Invalid Gym enrollment receipt")
        HttpURLConnection.HTTP_CONFLICT -> GymEnrollReply.Conflict(code())
        else -> GymEnrollReply.Rejected(status, code())
    }

    private fun receipt(request: GymEnrollRequest): GymEnrollReceipt? {
        if (!matches(request) || !validSupport()) return null
        val epoch = text("producer_epoch")?.takeIf(GymControlWire.uuid::matches)
        val proof = text("proof")?.takeIf(GymControlWire.proof::matches)
        if (epoch == null || proof == null) return null
        return GymEnrollReceipt(
            request.identity.runId,
            request.identity.episodeId,
            epoch,
            proof,
            request.ingress,
            reason(),
            text(GYM_TOOL_POLICY_DIGEST),
        )
    }

    private fun matches(request: GymEnrollRequest): Boolean = listOf(
        policyMatches(request),
        text("schema") == GYM_SCHEMA,
        text("run_id") == request.identity.runId,
        text(GYM_EPISODE_FIELD) == request.identity.episodeId,
        text(INGRESS) == request.ingress,
        GymControlWire.uuid.matches(request.identity.runId),
        GymControlWire.uuid.matches(request.identity.episodeId),
    ).all { it }

    private fun policyMatches(request: GymEnrollRequest): Boolean {
        val policy = request.toolPolicy
        if (policy == null || flag("supported") == false) return body?.keys == GymControlWire.receiptFields
        return body?.keys == GymControlWire.receiptFields + GYM_TOOL_POLICY_DIGEST &&
            text(GYM_TOOL_POLICY_DIGEST) == ToolSurfacePolicyCodec.digest(policy)
    }

    private fun validSupport(): Boolean = when (flag("supported")) {
        true -> body?.get(GYM_REASON) == JsonNull
        false -> reason() != null
        null -> false
    }

    fun mutation(episodeId: String, expected: String): GymMutationReply = when (status) {
        HttpURLConnection.HTTP_OK -> {
            val matching = text(GYM_EPISODE_FIELD) == episodeId && text("status") == expected
            if (matching && body?.keys == GymControlWire.mutationFields) {
                GymMutationReply.Ok(episodeId, expected)
            } else {
                GymMutationReply.Malformed("Invalid Gym mutation receipt")
            }
        }
        HttpURLConnection.HTTP_NOT_FOUND -> GymMutationReply.NotFound
        HttpURLConnection.HTTP_CONFLICT -> GymMutationReply.Conflict(code())
        else -> GymMutationReply.Rejected(status, code())
    }

    private fun flag(field: String): Boolean? =
        (body?.get(field) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

    private fun reason(): String? = text(GYM_REASON)?.takeIf(GymControlWire.code::matches)

    private fun text(field: String): String? = JsonScalars.strIfString(body?.get(field))
        .takeUnless { it.isBlank() || it.any(Char::isISOControl) }
        ?.takeUnless { mgmtKey in it || (!nativeKey.isNullOrEmpty() && nativeKey in it) }
}
