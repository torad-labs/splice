// NEW: v0.4.0 FEATURES.md §8 — the Streamable HTTP face of the MCP host (MCP 2025-11-25):
// POST carries one JSON-RPC message and answers with JSON (initialize mints `Mcp-Session-Id`),
// GET opens the server-to-client notification stream as text/event-stream, DELETE ends the
// session. Everything protocol-shaped lives in McpHost; this file only speaks ktor.
package splice.control.mcp

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import splice.client.mcp.MCP_CALLER_HEADER
import splice.client.mcp.MCP_HEAD_HEADER
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.client.SESSION_HEADER
import splice.core.turn.ActiveToolSurface
import splice.core.util.HandledFailures
import splice.http.SseChannelResponse
import splice.http.SseWrite
import java.nio.charset.CharacterCodingException

private const val MCP_SESSION_HEADER = "Mcp-Session-Id"
private const val PROTOCOL_HEADER = "MCP-Protocol-Version"
private const val PING_MS = 15_000L

public class McpRoutes(
    private val host: McpHost,
    private val policyResolver: McpPolicyLookup? = host.policyResolver,
) {
    private fun surface(headers: Headers): ActiveToolSurface? = policyResolver?.resolve(
        headers[LocalLaunchHeaders.GYM_SESSION] ?: headers[SESSION_HEADER],
        headers[LAUNCH_OWNER_HEADER],
        headers[MCP_HEAD_HEADER],
    )

    public suspend fun post(call: ApplicationCall) {
        val name = call.parameters["name"].orEmpty()
        val headers = call.request.headers
        val entry = McpEntryNames(headers[MCP_HEAD_HEADER], headers[MCP_CALLER_HEADER], surface(headers))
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
        val reply = host.post(name, headers[MCP_SESSION_HEADER], body, headers[PROTOCOL_HEADER], entry)
        reply.sessionId?.let { call.response.header(MCP_SESSION_HEADER, it) }
        val answer = reply.body
        if (answer == null) {
            call.respond(HttpStatusCode.fromValue(reply.status))
        } else {
            call.respondText(answer, ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
        }
    }

    private suspend fun document(call: ApplicationCall, name: String, entry: McpEntryNames): String =
        if (host.requiresUtf8(name, entry)) {
            call.receive<ByteArray>().decodeToString(throwOnInvalidSequence = true)
        } else {
            call.receiveText()
        }

    public suspend fun stream(call: ApplicationCall) {
        val name = call.parameters["name"].orEmpty()
        val sessionId = call.request.headers[MCP_SESSION_HEADER]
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
        val sessionId = call.request.headers[MCP_SESSION_HEADER]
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
        val entry = McpEntryNames(headers[MCP_HEAD_HEADER], headers[MCP_CALLER_HEADER], surface(headers))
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
        val reply = host.compact.post(name, headers[MCP_SESSION_HEADER], body, headers[PROTOCOL_HEADER], entry)
        reply.sessionId?.let { call.response.header(MCP_SESSION_HEADER, it) }
        val answer = reply.body
        if (answer == null) {
            call.respond(HttpStatusCode.fromValue(reply.status))
        } else {
            call.respondText(answer, ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
        }
    }

    /** Compact projection is request-response only; MCP's answer for no server-push SSE stream is 405. */
    public suspend fun compactStream(call: ApplicationCall) {
        call.respond(HttpStatusCode.MethodNotAllowed)
    }

    public suspend fun compactDelete(call: ApplicationCall) {
        val name = call.parameters["name"].orEmpty()
        host.compact.endSession(name, call.request.headers[MCP_SESSION_HEADER])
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
                channel.onReceiveCatching { it.getOrNull()?.let { text -> "event: message\ndata: $text\n\n" } ?: "" }
                onTimeout(PING_MS) { ": ping\n\n" }
            }
            if (frame.isNullOrEmpty()) return
            write(frame)
        }
    }
}
