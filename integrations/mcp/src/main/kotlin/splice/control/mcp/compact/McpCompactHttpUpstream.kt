// Streamable HTTP upstream session manager used by `McpCompactHost` to proxy configured/registered HTTP MCP servers
// (such as HTTP-mode `temple` or remote `exa`) without exposing upstream credentials to the client.
package splice.control.mcp.compact

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpReply
import splice.control.mcp.RPC_SERVER_ERROR
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// why: keeps upstream session cache bounded across long daemon lifetimes.
private const val COMPACT_MAX_UPSTREAM_SESSIONS = 256

// why: bounds re-init lock memory independently of session count while avoiding cross-session contention.
private const val SESSION_INIT_LOCKS = 64

// why: upstreams that answer a lost session with a JSON-RPC error instead of HTTP 404/400 word it in these ways.
private val STALE_SESSION_MESSAGE = Regex(
    """\b(?:invalid|unknown|no valid) session|\bsession (?:id )?(?:not found|(?:has )?expired|terminated|closed)""",
    RegexOption.IGNORE_CASE,
)

/** Manages Streamable HTTP exchanges and upstream session IDs for `/mcp/compact/{name}`. */
internal class McpCompactHttpUpstream(
    private val codec: JsonRpcCodec,
    private val log: LogSink,
    private val transport: CompactHttpExchange = JdkCompactHttpExchange(),
) {
    // Each successful handshake is a separate generation, even when the upstream reuses its id.
    private class UpstreamSession(val serverName: String, val upstreamSessionId: String?) {
        fun rejected(
            id: JsonElement,
            reply: CompactHttpReply,
            rpc: JsonObject?,
        ): Boolean {
            val lostByStatus = reply.status == HttpStatus.BAD_REQUEST || reply.status == HttpStatus.NOT_FOUND
            val answered = rpc?.get("id") ?: JsonNull
            val lostByMessage = JsonScalars.str(rpc?.get("error") as? JsonObject, "message")
                ?.takeIf { answered == JsonNull || answered == id }
                ?.let { STALE_SESSION_MESSAGE.containsMatchIn(it) } == true
            return upstreamSessionId != null && (lostByStatus || lostByMessage)
        }
    }

    private data class Ensured(val key: String, val session: UpstreamSession, val created: Boolean)

    private val sessions = ConcurrentHashMap<String, UpstreamSession>()
    private val initLocks = Array(SESSION_INIT_LOCKS) { Mutex() }
    private val wire = CompactHttpWire(codec)

    fun resolveTarget(name: String, entry: JsonObject): CompactHttpTarget? = wire.resolveTarget(name, entry)

    suspend fun initialize(target: CompactHttpTarget, request: JsonObject): McpReply {
        val reply = send(target, null, null, codec.encode(request))
            ?: return unavailable(request["id"] ?: JsonPrimitive(0), target.name)
        val localSessionId = UUID.randomUUID().toString()
        recordSession(localSessionId, UpstreamSession(target.name, reply.sessionId))
        val parsed = wire.extractJsonRpc(reply, request["id"])
        return if (parsed != null) {
            McpReply(HttpStatus.OK, codec.encode(parsed), localSessionId)
        } else {
            unavailable(request["id"] ?: JsonPrimitive(0), target.name, "upstream returned HTTP ${reply.status}")
        }
    }

    suspend fun forward(
        target: CompactHttpTarget,
        localSessionId: String?,
        protocolVersion: String?,
        request: JsonObject,
    ): McpReply {
        val id = request["id"] ?: JsonPrimitive(0)
        val ensured = ensureSession(target, localSessionId)
            ?: return unavailable(id, target.name, "upstream initialize failed")
        val body = codec.encode(request)
        val reply = send(target, ensured.session.upstreamSessionId, protocolVersion, body)
            ?: return unavailable(id, target.name)
        val rpc = wire.extractJsonRpc(reply, id)
        return if (!ensured.created && ensured.session.rejected(id, reply, rpc)) {
            retryOnce(target, id, ensured, protocolVersion, body)
        } else {
            decodeForwardReply(target.name, id, ensured.key, reply, rpc)
        }
    }

    // why: the one retry a stale rejection earns; its reply is final whatever it says.
    private suspend fun retryOnce(
        target: CompactHttpTarget,
        id: JsonElement,
        stale: Ensured,
        protocolVersion: String?,
        body: String,
    ): McpReply {
        val fresh = establish(target, stale.key, stale.session)
            ?: return unavailable(id, target.name, "upstream re-initialize failed")
        val reply = send(target, fresh.session.upstreamSessionId, protocolVersion, body)
            ?: return unavailable(id, target.name)
        return decodeForwardReply(target.name, id, fresh.key, reply, wire.extractJsonRpc(reply, id))
    }

    private fun decodeForwardReply(
        name: String,
        id: JsonElement,
        localSessionId: String,
        reply: CompactHttpReply,
        rpc: JsonObject?,
    ): McpReply {
        if (wire.isEmptySuccess(reply)) return McpReply(HttpStatus.ACCEPTED, null, localSessionId)
        return if (rpc != null) {
            McpReply(HttpStatus.OK, codec.encode(rpc), localSessionId)
        } else {
            unavailable(id, name, "upstream returned HTTP ${reply.status}")
        }
    }

    suspend fun endSession(target: CompactHttpTarget, localSessionId: String?): Boolean {
        val existing = localSessionId?.let(sessions::remove) ?: return false
        closeUpstream(target, existing)
        return true
    }

    private suspend fun closeUpstream(target: CompactHttpTarget, session: UpstreamSession) {
        val upstreamId = session.upstreamSessionId ?: return
        val headers = wire.buildHeaders(target, upstreamId, null, includeBodyHeaders = false)
        Cancellables.runCatchingCancellable { transport.exchange("DELETE", target.url, headers, null) }
            .onFailure { HandledFailures.record("mcp.compact.upstream_delete", it, log) }
    }

    private suspend fun ensureSession(target: CompactHttpTarget, localSessionId: String?): Ensured? {
        val key = localSessionId ?: UUID.randomUUID().toString()
        val existing = sessions[key]?.takeIf { it.serverName == target.name }
        return if (existing != null) Ensured(key, existing, created = false) else establish(target, key, stale = null)
    }

    /**
     * Gives [key] a live upstream session. With [stale] set, the caller was rejected on that generation: if another
     * caller already replaced it the replacement is used, and if the session was ended meanwhile nothing is created.
     */
    private suspend fun establish(target: CompactHttpTarget, key: String, stale: UpstreamSession?): Ensured? =
        initLocks[key.hashCode().mod(initLocks.size)].withLock {
            val current = sessions[key]?.takeIf { it.serverName == target.name }
            when {
                current != null && current !== stale -> Ensured(key, current, created = false)
                stale != null && current == null -> null
                else -> startUpstreamSession(target, key, stale)
            }
        }

    private suspend fun startUpstreamSession(
        target: CompactHttpTarget,
        key: String,
        stale: UpstreamSession?,
    ): Ensured? {
        val fresh = handshake(target) ?: return null
        if (stale == null) {
            recordSession(key, fresh)
        } else if (!sessions.replace(key, stale, fresh)) {
            // why: the session ended while this init ran; close the new upstream session rather than resurrect it.
            closeUpstream(target, fresh)
            return null
        }
        return Ensured(key, fresh, created = true)
    }

    // why: a session is published only after the upstream accepted `initialize` with a result and acknowledged
    // `notifications/initialized`; a half-open one is closed, never handed to callers.
    private suspend fun handshake(target: CompactHttpTarget): UpstreamSession? {
        val init = wire.compactInitMessage()
        val initReply = send(target, null, null, codec.encode(init))
            ?.takeIf { it.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS }
            ?.takeIf { wire.extractJsonRpc(it, init["id"])?.get("result") != null }
            ?: return null
        val session = UpstreamSession(target.name, initReply.sessionId)
        val ack = send(target, initReply.sessionId, null, codec.encode(codec.notification("notifications/initialized")))
        if (ack != null && ack.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS) return session
        closeUpstream(target, session)
        return null
    }

    private suspend fun send(
        target: CompactHttpTarget,
        upstreamSessionId: String?,
        protocolVersion: String?,
        body: String,
    ): CompactHttpReply? = Cancellables.runCatchingCancellable {
        val headers = wire.buildHeaders(target, upstreamSessionId, protocolVersion, includeBodyHeaders = true)
        transport.exchange("POST", target.url, headers, body)
    }.onFailure { failure ->
        HandledFailures.record("mcp.compact.upstream_post", failure, log)
        val why = SafeFailureText.render(failure)
        log("[mcp-compact] ${LogSafe.str(target.name)}: upstream request failed (${LogSafe.str(why)})\n")
    }.getOrNull()

    private fun recordSession(localId: String, session: UpstreamSession) {
        if (sessions.size >= COMPACT_MAX_UPSTREAM_SESSIONS) {
            sessions.keys.firstOrNull()?.let(sessions::remove)
        }
        sessions[localId] = session
    }

    private fun unavailable(id: JsonElement, name: String, detail: String = "upstream unreachable"): McpReply =
        McpReply(
            HttpStatus.SERVICE_UNAVAILABLE,
            codec.encode(codec.error(id, RPC_SERVER_ERROR, "compact MCP upstream '$name': $detail")),
        )
}
