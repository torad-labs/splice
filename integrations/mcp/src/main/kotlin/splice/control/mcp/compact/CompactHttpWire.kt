// Streamable HTTP wire helpers for `/mcp/compact/{name}`: target parsing, loop guard, headers, and SSE/JSON decode.
package splice.control.mcp.compact

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.control.mcp.JsonRpcCodec
import splice.core.GATEWAY_VERSION
import splice.core.mcp.MCP_HEAD_HEADER
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.mcp.harness.stdio.McpSseEvents
import java.net.URI
import java.net.URISyntaxException

private const val COMPACT_SSE_DATA_PREFIX = "data:"

internal class CompactHttpWire(private val codec: JsonRpcCodec) {
    fun resolveTarget(name: String, entry: JsonObject): CompactHttpTarget? {
        val type = JsonScalars.str(entry, "type")
        val url = JsonScalars.str(entry, "url")?.takeIf(String::isNotBlank) ?: return null
        val headers = readHeaders(entry["headers"] as? JsonObject)
        return if (isHttpTransport(type) && !isRecursiveSpliceUrl(url, headers)) {
            CompactHttpTarget(name, url, headers)
        } else {
            null
        }
    }

    fun compactInitMessage(): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", JsonPrimitive("compact-init"))
        put("method", "initialize")
        put(
            "params",
            buildJsonObject {
                put("protocolVersion", "2025-11-25")
                put("capabilities", buildJsonObject {})
                put(
                    "clientInfo",
                    buildJsonObject {
                        put("name", "splice-mcp-compact")
                        put("version", GATEWAY_VERSION)
                    },
                )
            },
        )
    }

    fun buildHeaders(
        target: CompactHttpTarget,
        upstreamSessionId: String?,
        protocolVersion: String?,
        includeBodyHeaders: Boolean,
    ): Map<String, String> {
        val own = buildMap {
            if (includeBodyHeaders) {
                put("Content-Type", "application/json")
                put("Accept", "application/json, text/event-stream")
            }
            upstreamSessionId?.takeIf(String::isNotBlank)?.let { put(UPSTREAM_SESSION_HEADER, it) }
            protocolVersion?.takeIf(String::isNotBlank)?.let { put(UPSTREAM_PROTOCOL_HEADER, it) }
        }
        // Header names have no case, so a configured spelling of one of ours would be sent beside it.
        return target.headers.filterKeys { name -> own.keys.none { it.equals(name, ignoreCase = true) } } + own
    }

    fun succeeded(reply: CompactHttpReply): Boolean = reply.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS

    /** What [reply] says to request [id], under that id, or null when it says nothing to it. */
    fun answer(reply: CompactHttpReply, id: JsonElement): JsonObject? {
        val text = reply.body.trimStart()
        val messages: Sequence<String> = when {
            text.isEmpty() -> emptySequence()
            isSseBody(reply.contentType, text) -> events(text)
            else -> sequenceOf(text)
        }
        return messages.mapNotNull(codec::parse).firstOrNull { answers(it, id) }?.let { codec.withId(it, id) }
    }

    /** Whether [message] is the result or error of request [id]. An error with no id answers it too: that is how an
     *  upstream refuses a request it did not read as far as the id. */
    fun answers(message: JsonObject, id: JsonElement): Boolean {
        val unaddressed = (message["id"] ?: JsonNull) == JsonNull && message["error"] is JsonObject
        return codec.answers(message, id) || (unaddressed && codec.method(message).isEmpty())
    }

    /** Whether [message], as one event carried it, answers request [id]. */
    fun answers(message: String, id: JsonElement): Boolean = codec.parse(message)?.let { answers(it, id) } == true

    fun eventStream(contentType: String?): Boolean =
        contentType.orEmpty().substringBefore(';').trim().equals("text/event-stream", ignoreCase = true)

    private fun isHttpTransport(type: String?): Boolean = type == null || type == "http" || type == "sse"

    private fun isSseBody(contentType: String?, trimmedBody: String): Boolean =
        eventStream(contentType) ||
            trimmedBody.startsWith("event:") ||
            trimmedBody.startsWith(COMPACT_SSE_DATA_PREFIX)

    private fun events(body: String): Sequence<String> {
        val events = McpSseEvents(body.reader().buffered())
        return generateSequence { events.next()?.data }
    }

    private fun readHeaders(obj: JsonObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        obj.forEach { (k, v) -> JsonScalars.str(v)?.let { out[k] = it } }
        return out
    }

    private fun isRecursiveSpliceUrl(url: String, headers: Map<String, String>): Boolean {
        if (headers.keys.any { it.equals(MCP_HEAD_HEADER, ignoreCase = true) }) return true
        return try {
            val uri = URI(url)
            val host = uri.host?.lowercase()
            val loopback = host in setOf("127.0.0.1", "localhost", "::1", "[::1]")
            loopback && uri.path.orEmpty().startsWith("/mcp/compact/")
        } catch (failure: URISyntaxException) {
            HandledFailures.record("mcp.compact.parse_url", failure)
            true
        }
    }
}
