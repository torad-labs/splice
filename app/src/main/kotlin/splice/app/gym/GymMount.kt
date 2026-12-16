package splice.app.gym

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.Door
import splice.core.turn.GYM_EPISODE_FIELD
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.http.ClientConnectionClose
import splice.server.caller.NativeKeyVerdict
import java.io.IOException
import java.nio.charset.CharacterCodingException

// A policy can hold two lists of 512 patterns of 256 UTF-16 units. Only enrollment
// may grow beyond one v1 line, and only a valid tool_policy unlocks the extra space.
private const val ENROLLMENT_BYTES = 1_048_576
private const val GYM_REQUESTS = "/api/gym/requests/v1"
private val ndjson = ContentType.parse("application/x-ndjson")

internal class GymMount(private val grants: GymGrants, private val guard: ControlGuard) {
    fun register(route: Route) {
        route.post("$GYM_REQUESTS/native-key/verify") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            guard.guarded(call, Door.MANAGEMENT_KEY) { verify(call) }
        }
        route.route("$GYM_REQUESTS/episodes") {
            post { guard.guarded(call, Door.MANAGEMENT_KEY) { enroll(call) } }
            get("/{episode_id}/stream") { guard.guarded(call, Door.MANAGEMENT_KEY) { stream(call) } }
            post("/{episode_id}/close") { guard.guarded(call, Door.MANAGEMENT_KEY) { close(call) } }
            delete("/{episode_id}") { guard.guarded(call, Door.MANAGEMENT_KEY) { revoke(call) } }
        }
    }

    private suspend fun verify(call: ApplicationCall) {
        val body = read(call)?.let { JsonScalars.strictObjectOrNull(Json, it) }
        val key = JsonScalars.strIfString(body?.get("key"))
        val command = JsonScalars.strIfString(body?.get("command"))
        val reader = GymEnrollment.Reader
        val valid = reader.validField(key) && reader.validField(command)
        if (body?.keys != setOf("key", "command") || !valid) {
            return error(call, HttpStatusCode.BadRequest, "invalid_request")
        }
        val verdict = grants.nativeGym?.verifyKey(key, command) ?: NativeKeyVerdict.Refused("server_unavailable")
        reply(call, HttpStatusCode.OK, verification(verdict))
    }

    private fun verification(verdict: NativeKeyVerdict): JsonObject = buildJsonObject {
        when (verdict) {
            is NativeKeyVerdict.Eligible -> {
                put("eligible", true)
                put("key_id", verdict.keyId)
                put("person", verdict.person)
                put("command", verdict.command)
            }
            is NativeKeyVerdict.Refused -> {
                put("eligible", false)
                put("reason", verdict.reason)
            }
        }
    }

    private suspend fun enroll(call: ApplicationCall) {
        val binding = read(call, ENROLLMENT_BYTES)?.let(GymEnrollment.Reader::parse)
            ?: return error(call, HttpStatusCode.BadRequest, "invalid_enrollment")
        val launcher = GymLauncher.Capture.of(binding.pid)
            ?: return error(call, HttpStatusCode.BadRequest, "invalid_launcher")
        val grant = grants.enroll(binding, launcher)
            ?: return error(call, HttpStatusCode.Conflict, "binding_unavailable")
        reply(call, HttpStatusCode.Created, grant.receipt())
    }

    private suspend fun read(call: ApplicationCall, limit: Int = GYM_LINE_BYTES): String? {
        val input = call.receiveChannel()
        var buffer = ByteArray(GYM_LINE_BYTES + 1)
        var size = 0
        while (size <= limit && input.awaitContent(1)) {
            if (size == buffer.size) buffer = buffer.copyOf(minOf(limit + 1, size * 2))
            val count = input.readAvailable(buffer, size, buffer.size - size)
            if (count < 0) break
            size += count
        }
        if (size > limit) return null
        return try {
            buffer.decodeToString(0, size, throwOnInvalidSequence = true)
        } catch (invalid: CharacterCodingException) {
            HandledFailures.record("gym.invalid_encoding", invalid)
            null
        }
    }

    private suspend fun stream(call: RoutingCall) {
        val episode = grants.find(call.parameters[GYM_EPISODE_FIELD].orEmpty()) ?: return missing(call)
        val drained = episode.subscribe() ?: return error(call, HttpStatusCode.Conflict, "stream_unavailable")
        try {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(GymContent(call, episode, grants))
            drained.await()
        } finally {
            grants.retire(episode.stream.episode)
            episode.responseEnded()
        }
    }

    private suspend fun close(call: ApplicationCall) {
        val episode = grants.find(call.parameters[GYM_EPISODE_FIELD].orEmpty()) ?: return missing(call)
        if (!episode.close()) return error(call, HttpStatusCode.Conflict, "not_open")
        receipt(call, episode.stream.episode, "closed")
    }

    private suspend fun revoke(call: ApplicationCall) {
        val id = call.parameters[GYM_EPISODE_FIELD].orEmpty()
        if (!grants.revoke(id)) return missing(call)
        receipt(call, id, "revoked")
    }

    private suspend fun receipt(call: ApplicationCall, id: String, status: String) {
        val body = buildJsonObject {
            put(GYM_EPISODE_FIELD, id)
            put("status", status)
        }
        reply(call, HttpStatusCode.OK, body)
    }

    private suspend fun missing(call: ApplicationCall) = error(call, HttpStatusCode.NotFound, "not_found")

    private suspend fun error(call: ApplicationCall, status: HttpStatusCode, code: String) {
        reply(call, status, buildJsonObject { put("error", code) })
    }

    private suspend fun reply(call: ApplicationCall, status: HttpStatusCode, body: JsonObject) {
        if (!call.response.headers.contains(HttpHeaders.CacheControl)) {
            call.response.header(HttpHeaders.CacheControl, "no-store")
        }
        call.respondText(body.toString(), ContentType.Application.Json, status)
    }
}

private class GymContent(
    private val call: RoutingCall,
    private val episode: GymEpisode,
    private val grants: GymGrants,
) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType = ndjson

    override suspend fun writeTo(channel: ByteWriteChannel) {
        try {
            // The supervisor waits for 200 before starting inference. Ktor buffers a fully read GET's headers;
            // flushing an empty ByteChannel does nothing. Flush the committed headers without inventing a record.
            (call.pipelineCall.engineCall as? NettyApplicationCall)?.context?.flush()
            coroutineScope {
                val disconnect = launch {
                    ClientConnectionClose.await(call)
                    grants.retire(episode.stream.episode)
                }
                try {
                    episode.pump(GymChannel(channel))
                } finally {
                    disconnect.cancel()
                }
            }
        } catch (closed: IOException) {
            HandledFailures.record("gym.stream_closed", closed)
        }
    }
}

private class GymChannel(private val channel: ByteWriteChannel) : GymWrite {
    override suspend fun invoke(line: ByteArray) {
        channel.writeFully(line)
        channel.flush()
    }

    override suspend fun finish() {
        channel.flushAndClose()
    }
}
