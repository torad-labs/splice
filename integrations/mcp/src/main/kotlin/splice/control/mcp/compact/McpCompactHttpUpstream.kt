// Streamable HTTP upstream session manager used by `McpCompactHost` to proxy configured/registered HTTP MCP servers
// (such as HTTP-mode `temple` or remote `exa`) without exposing upstream credentials to the client.
package splice.control.mcp.compact

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpReply
import splice.control.mcp.RPC_SERVER_ERROR
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// why: keeps upstream session cache bounded across long daemon lifetimes.
private const val COMPACT_MAX_UPSTREAM_SESSIONS = 256

/** Manages Streamable HTTP exchanges and upstream session IDs for `/mcp/compact/{name}`. */
internal class McpCompactHttpUpstream(
    private val codec: JsonRpcCodec,
    private val log: LogSink,
    private val transport: CompactHttpExchange = JdkCompactHttpExchange(),
) {
    private data class UpstreamSession(val serverName: String, val upstreamSessionId: String?)

    private val sessions = ConcurrentHashMap<String, UpstreamSession>()
    private val wire = CompactHttpWire(codec)

    fun resolveTarget(name: String, entry: JsonObject): CompactHttpTarget? = wire.resolveTarget(name, entry)

    suspend fun initialize(target: CompactHttpTarget, request: JsonObject): McpReply {
        val reply = send(target, null, null, codec.encode(request))
            ?: return unavailable(request["id"] ?: JsonPrimitive(0), target.name)
        val localSessionId = UUID.randomUUID().toString()
        recordSession(localSessionId, target.name, reply.sessionId)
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
        val reply = send(target, ensured.second, protocolVersion, codec.encode(request))
            ?: return unavailable(id, target.name)
        return decodeForwardReply(target.name, id, ensured.first, reply)
    }

    private fun decodeForwardReply(
        name: String,
        id: JsonElement,
        localSessionId: String,
        reply: CompactHttpReply,
    ): McpReply {
        if (wire.isEmptySuccess(reply)) return McpReply(HttpStatus.ACCEPTED, null, localSessionId)
        val parsed = wire.extractJsonRpc(reply, id)
        return if (parsed != null) {
            McpReply(HttpStatus.OK, codec.encode(parsed), localSessionId)
        } else {
            unavailable(id, name, "upstream returned HTTP ${reply.status}")
        }
    }

    suspend fun endSession(target: CompactHttpTarget, localSessionId: String?): Boolean {
        val existing = localSessionId?.let(sessions::remove) ?: return false
        val upstreamId = existing.upstreamSessionId ?: return true
        val headers = wire.buildHeaders(target, upstreamId, null, includeBodyHeaders = false)
        Cancellables.runCatchingCancellable { transport.exchange("DELETE", target.url, headers, null) }
            .onFailure { HandledFailures.record("mcp.compact.upstream_delete", it, log) }
        return true
    }

    private suspend fun ensureSession(target: CompactHttpTarget, localSessionId: String?): Pair<String, String?>? {
        val existing = localSessionId?.let(sessions::get)?.takeIf { it.serverName == target.name }
        if (existing != null) return localSessionId to existing.upstreamSessionId
        val initReply = send(target, null, null, codec.encode(wire.compactInitMessage()))
            ?.takeIf { it.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS }
            ?: return null
        val sessionKey = localSessionId ?: UUID.randomUUID().toString()
        recordSession(sessionKey, target.name, initReply.sessionId)
        send(target, initReply.sessionId, null, codec.encode(codec.notification("notifications/initialized")))
        return sessionKey to initReply.sessionId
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

    private fun recordSession(localId: String, serverName: String, upstreamId: String?) {
        if (sessions.size >= COMPACT_MAX_UPSTREAM_SESSIONS) {
            sessions.keys.firstOrNull()?.let(sessions::remove)
        }
        sessions[localId] = UpstreamSession(serverName, upstreamId)
    }

    private fun unavailable(id: JsonElement, name: String, detail: String = "upstream unreachable"): McpReply =
        McpReply(
            HttpStatus.SERVICE_UNAVAILABLE,
            codec.encode(codec.error(id, RPC_SERVER_ERROR, "compact MCP upstream '$name': $detail")),
        )
}
