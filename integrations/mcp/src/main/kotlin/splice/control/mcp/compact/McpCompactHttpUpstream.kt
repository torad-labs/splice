// Streamable HTTP upstream session manager used by `McpCompactHost` to proxy configured/registered HTTP MCP servers
// without exposing upstream credentials to the client.
package splice.control.mcp.compact

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpReply
import splice.control.mcp.McpRequestBudget
import splice.control.mcp.RPC_SERVER_ERROR
import splice.control.mcp.RPC_TIMED_OUT
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// why: keeps upstream session cache bounded across long daemon lifetimes.
private const val COMPACT_MAX_UPSTREAM_SESSIONS = 256

// why: bounds re-init lock memory independently of session count while avoiding cross-session contention.
private const val SESSION_INIT_LOCKS = 64

/** What one POST to an upstream came to. */
private sealed class CompactSent {
    data class Replied(val reply: CompactHttpReply) : CompactSent()
    data object TimedOut : CompactSent()
    data object Unreachable : CompactSent()
}

/** Manages Streamable HTTP exchanges and upstream session IDs for `/mcp/compact/{name}`. */
internal class McpCompactHttpUpstream(
    private val codec: JsonRpcCodec,
    private val log: LogSink,
    private val requestTimeout: McpRequestBudget,
    private val transport: CompactHttpExchange,
) {
    private data class Ensured(val key: String, val session: UpstreamSession, val created: Boolean)

    private val sessions = ConcurrentHashMap<String, UpstreamSession>()
    private val initLocks = Array(SESSION_INIT_LOCKS) { Mutex() }
    private val wire = CompactHttpWire(codec)
    private val handshakeTimeout = COMPACT_HANDSHAKE_SECONDS.seconds

    fun resolveTarget(name: String, entry: JsonObject): CompactHttpTarget? = wire.resolveTarget(name, entry)

    suspend fun initialize(target: CompactHttpTarget, request: JsonObject): McpReply =
        when (val sent = send(target, null, null, request, handshakeTimeout)) {
            is CompactSent.Replied -> initialized(target, request, sent.reply)
            CompactSent.TimedOut, CompactSent.Unreachable -> undelivered(target.name, request, sent)
        }

    private fun initialized(target: CompactHttpTarget, request: JsonObject, reply: CompactHttpReply): McpReply {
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
        val sent = ask(target, ensured.session, protocolVersion, request)
        if (sent !is CompactSent.Replied) return undelivered(target.name, request, sent)
        val rpc = wire.extractJsonRpc(sent.reply, id)
        return if (!ensured.created && ensured.session.rejected(id, sent.reply, rpc)) {
            retryOnce(target, ensured, protocolVersion, request)
        } else {
            decodeForwardReply(target.name, id, ensured.key, sent.reply, rpc)
        }
    }

    /** One forwarded message; a request gets the live request budget. An upstream that runs past it is told to stop, so
     *  a retry does not run beside the work it gave up on. */
    private suspend fun ask(
        target: CompactHttpTarget,
        session: UpstreamSession,
        protocolVersion: String?,
        message: JsonObject,
    ): CompactSent {
        val id = message["id"]
        val budget = if (id == null) handshakeTimeout else requestTimeout()
        val sent = send(target, session.upstreamSessionId, protocolVersion, message, budget)
        if (sent == CompactSent.TimedOut && id != null) {
            val cancel = codec.timedOutCancel(id)
            send(target, session.upstreamSessionId, protocolVersion, cancel, handshakeTimeout)
        }
        return sent
    }

    // why: the one retry a stale rejection earns; its reply is final whatever it says.
    private suspend fun retryOnce(
        target: CompactHttpTarget,
        stale: Ensured,
        protocolVersion: String?,
        request: JsonObject,
    ): McpReply {
        val id = request["id"] ?: JsonPrimitive(0)
        val fresh = stale.session.replaceOnce {
            try {
                if (sessions[stale.key] === stale.session) {
                    startUpstreamSession(target, stale.key, stale.session)?.session
                } else {
                    null
                }
            } finally {
                // On failure or cancellation evict only the dead generation. Success has already replaced it.
                sessions.remove(stale.key, stale.session)
            }
        }?.takeIf { sessions[stale.key] === it } ?: return unavailable(id, target.name, "upstream re-initialize failed")
        val sent = ask(target, fresh, protocolVersion, request)
        if (sent !is CompactSent.Replied) return undelivered(target.name, request, sent)
        return decodeForwardReply(target.name, id, stale.key, sent.reply, wire.extractJsonRpc(sent.reply, id))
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
        Cancellables.runCatchingCancellable {
            withTimeoutOrNull(handshakeTimeout) { transport.exchange("DELETE", target.url, headers, null) }
                ?: log("[mcp-compact] ${LogSafe.str(target.name)}: upstream did not end its session in time\n")
        }.onFailure { HandledFailures.record("mcp.compact.upstream_delete", it, log) }
    }

    private suspend fun ensureSession(target: CompactHttpTarget, localSessionId: String?): Ensured? {
        val key = localSessionId ?: UUID.randomUUID().toString()
        val existing = sessions[key]?.takeIf { it.serverName == target.name }
        return if (existing != null) Ensured(key, existing, created = false) else establish(target, key)
    }

    // why: one handshake per unknown key, however many callers arrive together.
    private suspend fun establish(target: CompactHttpTarget, key: String): Ensured? =
        initLocks[key.hashCode().mod(initLocks.size)].withLock {
            sessions[key]?.takeIf { it.serverName == target.name }?.let { Ensured(key, it, created = false) }
                ?: startUpstreamSession(target, key, stale = null)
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
            withContext(NonCancellable) { closeUpstream(target, fresh) }
            return null
        }
        return Ensured(key, fresh, created = true)
    }

    // why: a session is published only after the upstream accepted `initialize` with a result and acknowledged
    // `notifications/initialized`; one that is not acknowledged, or whose caller is cancelled meanwhile, is closed
    // upstream and never handed to callers.
    private suspend fun handshake(target: CompactHttpTarget): UpstreamSession? {
        val init = wire.compactInitMessage()
        val initReply = replied(send(target, null, null, init, handshakeTimeout))
            ?.takeIf { it.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS }
            ?.takeIf { wire.extractJsonRpc(it, init["id"])?.get("result") != null }
            ?: return null
        val session = UpstreamSession(target.name, initReply.sessionId)
        val initialized = codec.notification("notifications/initialized")
        var acknowledged = false
        try {
            val ack = replied(send(target, session.upstreamSessionId, null, initialized, handshakeTimeout))
            acknowledged = ack != null && ack.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS
        } finally {
            if (!acknowledged) withContext(NonCancellable) { closeUpstream(target, session) }
        }
        return session.takeIf { acknowledged }
    }

    private suspend fun send(
        target: CompactHttpTarget,
        upstreamSessionId: String?,
        protocolVersion: String?,
        message: JsonObject,
        budget: Duration,
    ): CompactSent = Cancellables.runCatchingCancellable {
        val headers = wire.buildHeaders(target, upstreamSessionId, protocolVersion, includeBodyHeaders = true)
        withTimeoutOrNull(budget) { transport.exchange("POST", target.url, headers, codec.encode(message)) }
    }.fold(
        { reply ->
            if (reply == null) log("[mcp-compact] ${LogSafe.str(target.name)}: upstream did not answer in time\n")
            reply?.let(CompactSent::Replied) ?: CompactSent.TimedOut
        },
        { failure ->
            HandledFailures.record("mcp.compact.upstream_post", failure, log)
            val why = SafeFailureText.render(failure)
            log("[mcp-compact] ${LogSafe.str(target.name)}: upstream request failed (${LogSafe.str(why)})\n")
            CompactSent.Unreachable
        },
    )

    private fun replied(sent: CompactSent): CompactHttpReply? = (sent as? CompactSent.Replied)?.reply

    private fun recordSession(localId: String, session: UpstreamSession) {
        if (sessions.size >= COMPACT_MAX_UPSTREAM_SESSIONS) {
            sessions.keys.firstOrNull()?.let(sessions::remove)
        }
        sessions[localId] = session
    }

    /** A request's timeout is its own answer, as a hosted server's is: a gateway error would invite an automatic
     *  retry. */
    private fun undelivered(name: String, message: JsonObject, sent: CompactSent): McpReply {
        val id = message["id"]
        val detail = if (sent == CompactSent.TimedOut) "did not answer in time" else "upstream unreachable"
        return if (sent == CompactSent.TimedOut && id != null) {
            val words = "compact MCP upstream '$name': $detail"
            McpReply(HttpStatus.OK, codec.encode(codec.error(id, RPC_TIMED_OUT, words)))
        } else {
            unavailable(id ?: JsonPrimitive(0), name, detail)
        }
    }

    private fun unavailable(id: JsonElement, name: String, detail: String): McpReply =
        McpReply(
            HttpStatus.SERVICE_UNAVAILABLE,
            codec.encode(codec.error(id, RPC_SERVER_ERROR, "compact MCP upstream '$name': $detail")),
        )
}
