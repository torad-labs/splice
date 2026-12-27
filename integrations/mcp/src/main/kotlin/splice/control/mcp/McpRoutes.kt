// NEW: v0.4.0 FEATURES.md §8 — the Streamable HTTP face of the MCP host (MCP 2025-11-25):
// POST carries one JSON-RPC message and answers with JSON (initialize mints `Mcp-Session-Id`), or, for a tools/call
// that keeps its client waiting, with an event stream of the call's progress and then its answer,
// GET opens the server-to-client notification stream as text/event-stream, DELETE ends the
// session. Everything protocol-shaped lives in McpHost; this file only speaks ktor.
package splice.control.mcp

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import splice.control.mcp.compact.UPSTREAM_SESSION_HEADER
import splice.core.mcp.MCP_CALLER_HEADER
import splice.core.mcp.MCP_HEAD_HEADER
import splice.core.util.HandledFailures
import splice.http.SseChannelResponse
import splice.http.SseWrite
import java.io.IOException
import java.nio.charset.CharacterCodingException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private const val PROTOCOL_HEADER = "MCP-Protocol-Version"
private const val PING_MS = 15_000L
private const val PING = ": ping\n\n"

// why: a refusal is decided at once and its HTTP status tells the client what to do (404: initialize again), so the
// status is held this long. Claude Code gives up on a server it has heard nothing from for 60 seconds.
private const val STATUS_HELD_MS = 1_000L

// why: only the latest progress matters, so a slow client misses the oldest reports.
private const val PROGRESS_BUFFER = 64

/** The progress of one tools/call whose client reads its answer as a stream, carried in that call's coroutine context:
 *  what the server reports goes into the call's own answer instead of its session's stream. */
internal class McpCallProgress : AbstractCoroutineContextElement(McpCallProgressKey) {
    private val reports = Channel<String>(PROGRESS_BUFFER, BufferOverflow.DROP_OLDEST)
    val reported: ReceiveChannel<String> get() = reports

    fun report(notification: String) {
        reports.trySend(notification)
    }
}

internal object McpCallProgressKey : CoroutineContext.Key<McpCallProgress>

/** One admitted POST, asked of the host. */
private fun interface McpAsk {
    suspend operator fun invoke(): McpReply
}

public class McpRoutes(
    private val host: McpHost,
    private val policyResolver: McpPolicyLookup? = host.policyResolver,
) {
    private val codec = JsonRpcCodec()

    public suspend fun post(call: ApplicationCall) {
        val name = call.parameters["name"].orEmpty()
        val headers = call.request.headers
        val policy = policyResolver?.forRequest(headers, server = name)
        val entry = McpEntryNames(headers[MCP_HEAD_HEADER], headers[MCP_CALLER_HEADER], policy)
        val body = try {
            document(call, name, entry)
        } catch (failure: CharacterCodingException) {
            HandledFailures.record("mcp.routes.decode_utf8_body", failure)
            call.respondText(
                """{"jsonrpc":"2.0","id":0,"error":{"code":-32600,"message":"the body is not valid UTF-8 JSON"}}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        val ask = McpAsk {
            host.post(name, headers[UPSTREAM_SESSION_HEADER], body, headers[PROTOCOL_HEADER], entry)
        }
        if (takesStream(call) && callsTool(body)) answerWhileWaiting(call, ask) else answer(call, ask())
    }

    private fun takesStream(call: ApplicationCall): Boolean =
        call.request.headers[HttpHeaders.Accept].orEmpty()
            .contains(ContentType.Text.EventStream.toString(), ignoreCase = true)

    private fun callsTool(body: String): Boolean {
        val message = codec.parse(body) ?: return false
        return codec.kind(message) == RpcKind.REQUEST && codec.method(message) == "tools/call"
    }

    private suspend fun answer(call: ApplicationCall, reply: McpReply) {
        reply.sessionId?.let { call.response.header(UPSTREAM_SESSION_HEADER, it) }
        val answer = reply.body
        if (answer == null) {
            call.respond(HttpStatusCode.fromValue(reply.status))
        } else {
            call.respondText(answer, ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
        }
    }

    /** Answers a tools/call as JSON when the answer comes at once, else as an event stream begun while the call still
     *  runs. A client that leaves does not cancel its call: the call runs to its end here, as MCP asks. */
    private suspend fun answerWhileWaiting(call: ApplicationCall, ask: McpAsk): Unit = coroutineScope {
        val progress = McpCallProgress()
        val reply = async(progress) { ask() }
        val first = waiting(reply, progress.reported, STATUS_HELD_MS)
        if (first == null) {
            answer(call, reply.await())
        } else {
            try {
                call.respond(SseChannelResponse { out -> answerInto(out, first, reply, progress.reported) })
            } catch (failure: IOException) {
                HandledFailures.record("mcp.routes.stream_call_answer", failure)
            }
        }
    }

    private suspend fun answerInto(
        out: ByteWriteChannel,
        first: String,
        reply: Deferred<McpReply>,
        progress: ReceiveChannel<String>,
    ) {
        var frame: String? = first
        while (frame != null) {
            out.writeStringUtf8(frame)
            out.flush()
            frame = waiting(reply, progress, PING_MS)
        }
        reply.await().body?.let { out.writeStringUtf8(event(it)) }
    }

    /** The next frame for a client still waiting for [reply]: a progress report, or a ping once [pingAfterMs] passed.
     *  Null once the reply is in and every report before it was taken. */
    // select's onTimeout is the ping; kotlinx.coroutines still marks it experimental.
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun waiting(
        reply: Deferred<McpReply>,
        progress: ReceiveChannel<String>,
        pingAfterMs: Long,
    ): String? = select {
        progress.onReceive { event(it) }
        reply.onAwait { null }
        onTimeout(pingAfterMs) { PING }
    }

    private fun event(message: String): String = "event: message\ndata: $message\n\n"

    private suspend fun document(call: ApplicationCall, name: String, entry: McpEntryNames): String =
        if (host.requiresUtf8(name, entry)) {
            call.receive<ByteArray>().decodeToString(throwOnInvalidSequence = true)
        } else {
            call.receiveText()
        }

    public suspend fun stream(call: ApplicationCall) {
        val name = call.parameters["name"].orEmpty()
        val sessionId = call.request.headers[UPSTREAM_SESSION_HEADER]
        // a server the daemon answers itself sends nothing between requests: MCP's answer for no stream is 405
        if (answeredHere(call, name)) {
            call.respond(HttpStatusCode.MethodNotAllowed)
            return
        }
        if (!host.protocolAccepted(name, sessionId, call.request.headers[PROTOCOL_HEADER])) {
            call.respondText(
                """{"error":"unsupported MCP-Protocol-Version"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        val channel = host.openStream(name, sessionId)
        if (channel == null) {
            call.respondText("""{"error":"session not found"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
            return
        }
        try {
            call.respond(
                SseChannelResponse { out ->
                    out.writeStringUtf8(": open\n\n")
                    out.flush()
                    pump(channel) { frame ->
                        out.writeStringUtf8(frame)
                        out.flush()
                    }
                },
            )
        } finally {
            host.closeStream(name, sessionId)
        }
    }

    public suspend fun delete(call: ApplicationCall) {
        val name = call.parameters["name"].orEmpty()
        val sessionId = call.request.headers[UPSTREAM_SESSION_HEADER]
        // nothing is kept for a client of a server the daemon answers itself, so there is nothing to end
        if (answeredHere(call, name)) {
            call.respond(HttpStatusCode.OK)
            return
        }
        if (!host.protocolAccepted(name, sessionId, call.request.headers[PROTOCOL_HEADER])) {
            call.respond(HttpStatusCode.BadRequest)
            return
        }
        val ended = host.endSession(name, sessionId)
        call.respond(if (ended) HttpStatusCode.OK else HttpStatusCode.NotFound)
    }

    /** Always-on budgeted projection POST (`/mcp/compact/{name}`). */
    public suspend fun compactPost(call: ApplicationCall) {
        val name = call.parameters["name"].orEmpty()
        val headers = call.request.headers
        val policy = policyResolver?.forRequest(headers, server = name)
        val entry = McpEntryNames(headers[MCP_HEAD_HEADER], headers[MCP_CALLER_HEADER], policy)
        val body = try {
            document(call, name, entry)
        } catch (failure: CharacterCodingException) {
            HandledFailures.record("mcp.routes.compact_decode_utf8_body", failure)
            call.respondText(
                """{"jsonrpc":"2.0","id":0,"error":{"code":-32600,"message":"the body is not valid UTF-8 JSON"}}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        val session = headers[UPSTREAM_SESSION_HEADER]
        val reply = host.compact.post(name, session, body, headers[PROTOCOL_HEADER], entry)
        // Only initialize assigns a client ID. A parallel request can have no header yet and get a
        // private upstream session. Advertising that ID would change the client's transport mid-flight.
        val assigning = session == null && reply.sessionId != null
        val handshake = assigning && codec.parse(body)?.let(codec::method) == "initialize"
        answer(call, if (handshake) reply else reply.copy(sessionId = null))
    }

    /** Compact projection is request-response only; MCP's answer for no server-push SSE stream is 405. */
    public suspend fun compactStream(call: ApplicationCall) {
        call.respond(HttpStatusCode.MethodNotAllowed)
    }

    public suspend fun compactDelete(call: ApplicationCall) {
        val name = call.parameters["name"].orEmpty()
        host.compact.endSession(name, call.request.headers[UPSTREAM_SESSION_HEADER])
        call.respond(HttpStatusCode.OK)
    }

    /** Whether [name] is a server the daemon answers itself for this client, by the head and caller its entry names. */
    private fun answeredHere(call: ApplicationCall, name: String): Boolean =
        host.answeredHere(name, call.request.headers[MCP_HEAD_HEADER], call.request.headers[MCP_CALLER_HEADER])

    /** Notifications as SSE `message` events; a comment ping keeps the connection honest while idle. */
    // select's onTimeout is the ping; kotlinx.coroutines still marks it experimental.
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun pump(channel: ReceiveChannel<String>, write: SseWrite) {
        while (true) {
            val frame = select<String?> {
                channel.onReceiveCatching { it.getOrNull()?.let(::event) ?: "" }
                onTimeout(PING_MS) { PING }
            }
            if (frame.isNullOrEmpty()) return
            write(frame)
        }
    }
}
