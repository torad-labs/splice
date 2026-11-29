package splice.server.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import splice.core.auth.BearerScheme
import splice.core.server.SERVER_ROOT
import splice.core.topology.ServerOwnerIds
import splice.core.wire.HttpStatus
import splice.http.SseChannelResponse
import splice.server.KeyVerdict
import splice.server.ServerKey
import splice.server.ServerKeys
import splice.server.caller.AdminAccess
import splice.server.keys.KeyRevocations
import splice.server.load.DrainGate
import splice.share.RefusalVoice

/** Authenticated read routes; dispatch before the consuming key gate. The feed never promises historical replay. */
internal class KeyLifecycleRoute(
    private val keys: ServerKeys,
    private val access: AdminAccess,
    private val voice: RefusalVoice,
    private val drain: DrainGate,
) {
    private val stream = KeyRevocationStream(keys, access)

    suspend fun answered(call: ApplicationCall, path: List<String>): Boolean {
        if (call.request.httpMethod != HttpMethod.Get || !matches(path)) return false
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        if (drain.refusesRetiringAuth(call, voice)) return true
        val key = stream.keyOf(call)
        when {
            key == null -> voice.refuse(call, HttpStatus.UNAUTHORIZED, "a live server key is required")
            !access.allowsOwner(call, key.person) ->
                voice.refuse(call, HttpStatus.FORBIDDEN, "admin access is required")
            path == eventsPath -> feed(call)
            else -> status(call, path[PERSON_SEGMENT])
        }
        return true
    }

    private fun matches(path: List<String>): Boolean =
        path == eventsPath || path.size == STATUS_SEGMENTS && path.take(2) == peoplePath && path.last() == "status"

    private suspend fun status(call: ApplicationCall, raw: String) {
        val owner = ServerOwnerIds.read(raw)
            ?: return voice.refuse(call, HttpStatus.BAD_REQUEST, "person must be an email or plain owner ID")
        call.respondText(Json.encodeToString(keys.status(owner)), ContentType.Application.Json)
    }

    private suspend fun feed(call: ApplicationCall) {
        if (drain.refused(call, voice)) return
        val opened = keys.revocations.subscribe()
            ?: return voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, "the revocation feed is unavailable")
        opened.use {
            call.respond(SseChannelResponse { out -> stream.send(call, opened, out) })
        }
    }
}

private class KeyRevocationStream(private val keys: ServerKeys, private val access: AdminAccess) {
    fun keyOf(call: ApplicationCall): ServerKey? {
        val headers = call.request.headers
        val key = headers["x-api-key"]?.trim()?.takeIf(String::isNotEmpty)
            ?: BearerScheme.bearerToken(headers[HttpHeaders.Authorization])
        return (keys.verify(key) as? KeyVerdict.Admitted)?.key
    }

    suspend fun send(call: ApplicationCall, opened: KeyRevocations.Subscription, out: ByteWriteChannel) {
        if (!allowed(call)) return
        write(out, "event: resync\ndata: {}\n\n")
        while (true) {
            val received = withTimeoutOrNull(HEARTBEAT_MS) { opened.changes.receiveCatching() }
            if (received?.isClosed == true || !allowed(call)) break
            val change = received?.getOrNull()
            val frame = if (change == null) {
                ": keepalive\n\n"
            } else {
                "event: revoke\ndata: ${Json.encodeToString(change)}\n\n"
            }
            write(out, frame)
        }
    }

    private fun allowed(call: ApplicationCall): Boolean =
        keyOf(call)?.let { access.allowsOwner(call, it.person) } == true

    private suspend fun write(out: ByteWriteChannel, frame: String) {
        withTimeout(WRITE_MS) {
            out.writeStringUtf8(frame)
            out.flush()
        }
    }
}

private val peoplePath = listOf(SERVER_ROOT, "people")
private val eventsPath = listOf(SERVER_ROOT, "keys", "events")
private const val PERSON_SEGMENT = 2
private const val STATUS_SEGMENTS = 4
private const val HEARTBEAT_MS = 5_000L
private const val WRITE_MS = 5_000L
