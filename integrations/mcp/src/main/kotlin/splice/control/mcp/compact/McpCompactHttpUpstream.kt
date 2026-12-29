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
import splice.control.mcp.RpcKind
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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
    private data class Ensured(val key: CompactSessionKey, val session: UpstreamSession, val created: Boolean)

    private val sessions = CompactSessions()
    private val initLocks = Array(SESSION_INIT_LOCKS) { Mutex() }
    private val wire = CompactHttpWire(codec)
    private val handshakeTimeout = COMPACT_HANDSHAKE_SECONDS.seconds

    fun resolveTarget(name: String, entry: JsonObject): CompactHttpTarget? = wire.resolveTarget(name, entry)

    suspend fun initialize(target: CompactHttpTarget, request: JsonObject): McpReply =
        when (val sent = send(target, null, null, request, handshakeTimeout)) {
            is CompactSent.Replied -> initialized(target, request, sent.reply)
            CompactSent.TimedOut, CompactSent.Unreachable -> undelivered(target.name, request, sent)
        }

    /** The client's session begins only once the upstream accepted `initialize` with a result. */
    private suspend fun initialized(
        target: CompactHttpTarget,
        request: JsonObject,
        reply: CompactHttpReply,
    ): McpReply {
        val id = request.getValue("id")
        val answer = wire.answer(reply, id)
        return when {
            answer == null -> unanswered(id, target.name, reply)
            "error" in answer -> McpReply(HttpStatus.OK, codec.encode(answer))
            !wire.succeeded(reply) -> unanswered(id, target.name, reply)
            else -> {
                val key = CompactSessionKey(target.name, UUID.randomUUID().toString())
                recordSession(key, UpstreamSession(target, reply.sessionId))
                McpReply(HttpStatus.OK, codec.encode(answer), key.id)
            }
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
        val answer = wire.answer(sent.reply, id)
        return if (!ensured.created && ensured.session.rejected(sent.reply, answer)) {
            retryOnce(target, ensured, protocolVersion, request)
        } else {
            decodeForwardReply(ensured, request, sent.reply, answer)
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
        return decodeForwardReply(stale, request, sent.reply, wire.answer(sent.reply, id))
    }

    /** Only a request is owed an answer: a notification or a client's own reply is done once the upstream takes it. */
    private fun decodeForwardReply(
        ensured: Ensured,
        request: JsonObject,
        reply: CompactHttpReply,
        answer: JsonObject?,
    ): McpReply {
        val owed = codec.kind(request) == RpcKind.REQUEST
        return when {
            owed && answer != null -> McpReply(HttpStatus.OK, codec.encode(answer), ensured.key.id)
            !owed && wire.succeeded(reply) -> McpReply(HttpStatus.ACCEPTED, null, ensured.key.id)
            else -> unanswered(request["id"] ?: JsonPrimitive(0), ensured.key.server, reply)
        }
    }

    suspend fun endSession(target: CompactHttpTarget, localSessionId: String?): Boolean {
        val existing = localSessionId?.let { sessions.remove(CompactSessionKey(target.name, it)) } ?: return false
        closeUpstream(target, existing)
        return true
    }

    private suspend fun closeUpstream(target: CompactHttpTarget, session: UpstreamSession) {
        val upstreamId = session.upstreamSessionId ?: return
        val headers = wire.buildHeaders(target, upstreamId, null, includeBodyHeaders = false)
        Cancellables.runCatchingCancellable {
            withTimeoutOrNull(handshakeTimeout) { transport.exchange("DELETE", target.url, headers, null) { false } }
                ?: log("[mcp-compact] ${LogSafe.str(target.name)}: upstream did not end its session in time\n")
        }.onFailure { HandledFailures.record("mcp.compact.upstream_delete", it, log) }
    }

    private suspend fun ensureSession(target: CompactHttpTarget, localSessionId: String?): Ensured? {
        val key = CompactSessionKey(target.name, localSessionId ?: UUID.randomUUID().toString())
        val existing = sessions[key]
        return if (existing != null) Ensured(key, existing, created = false) else establish(target, key)
    }

    // why: one handshake per unknown key, however many callers arrive together.
    private suspend fun establish(target: CompactHttpTarget, key: CompactSessionKey): Ensured? =
        initLocks[key.hashCode().mod(initLocks.size)].withLock {
            sessions[key]?.let { Ensured(key, it, created = false) }
                ?: startUpstreamSession(target, key, stale = null)
        }

    private suspend fun startUpstreamSession(
        target: CompactHttpTarget,
        key: CompactSessionKey,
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
            ?.takeIf(wire::succeeded)
            ?.takeIf { wire.answer(it, init.getValue("id"))?.get("result") != null }
            ?: return null
        val session = UpstreamSession(target, initReply.sessionId)
        val initialized = codec.notification("notifications/initialized")
        var acknowledged = false
        try {
            val ack = replied(send(target, session.upstreamSessionId, null, initialized, handshakeTimeout))
            acknowledged = ack != null && wire.succeeded(ack)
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
        withTimeoutOrNull(budget) {
            transport.exchange("POST", target.url, headers, codec.encode(message)) { heard ->
                message["id"]?.let { id -> codec.parse(heard)?.let { wire.answers(it, id) } } == true
            }
        }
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

    private suspend fun recordSession(key: CompactSessionKey, session: UpstreamSession) {
        sessions.add(key, session)?.let { pushedOut ->
            withContext(NonCancellable) { closeUpstream(pushedOut.target, pushedOut) }
        }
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

    private fun unanswered(id: JsonElement, name: String, reply: CompactHttpReply): McpReply {
        val without = if (wire.succeeded(reply)) " without an answer to the request" else ""
        return unavailable(id, name, "upstream returned HTTP ${reply.status}$without")
    }

    private fun unavailable(id: JsonElement, name: String, detail: String): McpReply =
        McpReply(
            HttpStatus.SERVICE_UNAVAILABLE,
            codec.encode(codec.error(id, RPC_SERVER_ERROR, "compact MCP upstream '$name': $detail")),
        )
}
