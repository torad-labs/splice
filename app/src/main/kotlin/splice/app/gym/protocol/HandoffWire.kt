package splice.app.gym.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.gym.gymUuid
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** The handoff schema this release speaks. */
internal const val HANDOFF_SCHEMA = "splice.gym.handoff.v1"

/** Compatibility alias: the id the first gyms send, from before the schema had a Splice name. A run that opens with
 *  it is answered with it. Remove it once no supported gym sends it. */
private const val LEGACY_HANDOFF_SCHEMA = "qgre.gym.splice-handoff.v1"

// why: fd 5 carries one whole v1 message per datagram, never a continuation.
private const val MAX_PACKET_BYTES = 16_384

internal sealed class HandoffInbound {
    data class Ready(
        val runId: String,
        val episodeId: String,
        val ordinal: ULong,
        val schema: String = HANDOFF_SCHEMA,
    ) : HandoffInbound()

    data class Finished(
        val runId: String,
        val episodeId: String,
        val schema: String = HANDOFF_SCHEMA,
    ) : HandoffInbound()
    data class Invalid(val reason: String) : HandoffInbound()
}

internal data class HandoffEpisode(val runId: String, val episodeId: String)

internal data class HandoffTarget(val serverOrigin: String, val command: String, val sessionId: String)

internal data class HandoffGrant(val launchOwner: String, val proof: String, val authorization: String) {
    override fun toString(): String = "HandoffGrant(redacted)"
}

internal sealed class HandoffOutbound(val kind: String, val episode: HandoffEpisode) {
    class Grant(episode: HandoffEpisode, val target: HandoffTarget, val grant: HandoffGrant) :
        HandoffOutbound("grant", episode)

    class Unsupported(episode: HandoffEpisode, val reason: String) : HandoffOutbound("unsupported", episode)

    class Cancel(episode: HandoffEpisode) : HandoffOutbound("cancel", episode)
}

internal object HandoffWire {
    private val finishedKeys = setOf("schema", "kind", "run_id", "episode_id")
    private val readyKeys = finishedKeys + "ordinal"
    private val unsigned = Regex("0|[1-9][0-9]*")
    private val schemas = setOf(HANDOFF_SCHEMA, LEGACY_HANDOFF_SCHEMA)

    fun ordinal(text: String): ULong? = text.takeIf(unsigned::matches)?.toULongOrNull()

    fun ordinal(value: JsonElement?): ULong? =
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.let { ordinal(it) }

    fun decode(bytes: ByteArray): HandoffInbound {
        if (bytes.size > MAX_PACKET_BYTES) return HandoffInbound.Invalid("packet_too_large")
        val body = parse(bytes) ?: return HandoffInbound.Invalid("invalid_json")
        return decode(body)
    }

    private fun parse(bytes: ByteArray): JsonObject? = try {
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        JsonScalars.strictObjectOrNull(Json, text.toString())
    } catch (failure: CharacterCodingException) {
        HandledFailures.record("gym.handoff.encoding", failure)
        null
    }

    private fun decode(body: JsonObject): HandoffInbound {
        val run = JsonScalars.strIfString(body["run_id"])
        val episode = JsonScalars.strIfString(body["episode_id"])
        val kind = JsonScalars.strIfString(body["kind"])
        val number = if (body.keys == readyKeys) ordinal(body["ordinal"]) else null
        val validIds = listOf(run, episode).all(gymUuid::matches)
        val schema = JsonScalars.strIfString(body["schema"])
        return when {
            schema !in schemas -> HandoffInbound.Invalid("wrong_schema")
            !validIds -> HandoffInbound.Invalid("invalid_identity")
            kind == "ready" && number != null -> HandoffInbound.Ready(run, episode, number, schema.orEmpty())
            kind == "finished" && body.keys == finishedKeys -> HandoffInbound.Finished(run, episode, schema.orEmpty())
            else -> HandoffInbound.Invalid("invalid_packet")
        }
    }

    /** [frame] in [schema], the one the child opened its run with. */
    fun encode(frame: HandoffOutbound, schema: String = HANDOFF_SCHEMA): ByteArray? {
        val body = buildJsonObject {
            put("schema", schema)
            put("kind", frame.kind)
            put("run_id", frame.episode.runId)
            put("episode_id", frame.episode.episodeId)
            when (frame) {
                is HandoffOutbound.Grant -> {
                    put("server_origin", frame.target.serverOrigin)
                    put("command", frame.target.command)
                    put("session_id", frame.target.sessionId)
                    put("launch_owner", frame.grant.launchOwner)
                    put("proof", frame.grant.proof)
                    put("authorization", frame.grant.authorization)
                }
                is HandoffOutbound.Unsupported -> put("reason", frame.reason)
                is HandoffOutbound.Cancel -> Unit
            }
        }
        return JsonWire.bytes(body).takeIf { it.size <= MAX_PACKET_BYTES }
    }
}
