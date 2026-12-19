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
import splice.core.server.SERVER_ROOT
import splice.core.topology.identity.ServerOwnerIds
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.http.SseChannelResponse
import splice.http.SseFrameFormat
import splice.http.SseFraming
import splice.server.caller.AdminAccess
import splice.server.caller.KeyAdmission
import splice.server.keys.KeyRevocations
import splice.server.load.DrainGate
import splice.server.profile.ServerKeys

/** Authenticated read routes; dispatch before the consuming key gate. The feed never promises historical replay. */
internal class KeyLifecycleRoute(
    private val keys: ServerKeys,
    private val credentials: KeyAdmission,
    private val access: AdminAccess,
    private val voice: RefusalVoice,
    private val drain: DrainGate,
) {
    private val stream = KeyRevocationStream(credentials, access)

    suspend fun answered(call: ApplicationCall, path: List<String>): Boolean {
        if (call.request.httpMethod != HttpMethod.Get || !matches(path)) return false
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        if (drain.refusesRetiringAuth(call, voice)) return true
        val key = credentials.verified(call)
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

private class KeyRevocationStream(private val credentials: KeyAdmission, private val access: AdminAccess) {
    private val framing = SseFrameFormat()

    suspend fun send(call: ApplicationCall, opened: KeyRevocations.Subscription, out: ByteWriteChannel) {
        if (!allowed(call)) return
        write(out, framing.event("resync", "{}"))
        while (true) {
            val received = withTimeoutOrNull(REVOCATION_HEARTBEAT_MS) { opened.changes.receiveCatching() }
            if (received?.isClosed == true || !allowed(call)) break
            val change = received?.getOrNull()
            val frame = if (change == null) {
                SseFraming.KEEPALIVE_COMMENT
            } else {
                framing.event("revoke", Json.encodeToString(change))
            }
            write(out, frame)
        }
    }

    private fun allowed(call: ApplicationCall): Boolean =
        credentials.verified(call)?.let { access.allowsOwner(call, it.person) } == true

    private suspend fun write(out: ByteWriteChannel, frame: String) {
        withTimeout(REVOCATION_FRAME_WRITE_MS) {
            out.writeStringUtf8(frame)
            out.flush()
        }
    }
}

private val peoplePath = listOf(SERVER_ROOT, "people")
private val eventsPath = listOf(SERVER_ROOT, "keys", "events")

// why: The owner follows the two fixed prefix segments, server and people, in the normalized path.
private const val PERSON_SEGMENT = 2

// why: Only /server/people/{person}/status is a status read; extra segments belong to other routes.
private const val STATUS_SEGMENTS = 4

// why: Even with no revocations, recheck admin access and keep the idle SSE connection active every five seconds.
private const val REVOCATION_HEARTBEAT_MS = 5_000L

// why: A client that stops reading must not hold a bounded subscriber slot indefinitely while a frame flushes.
private const val REVOCATION_FRAME_WRITE_MS = 5_000L
