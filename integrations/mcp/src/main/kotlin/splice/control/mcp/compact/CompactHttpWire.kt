// Streamable HTTP wire helpers for `/mcp/compact/{name}`: target parsing, loop guard, headers, and SSE/JSON decode.
package splice.control.mcp.compact

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.mcp.MCP_HEAD_HEADER
import splice.control.mcp.JsonRpcCodec
import splice.core.GATEWAY_VERSION
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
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
    ): Map<String, String> = buildMap {
        putAll(target.headers)
        if (includeBodyHeaders) {
            put("Content-Type", "application/json")
            put("Accept", "application/json, text/event-stream")
        }
        upstreamSessionId?.takeIf(String::isNotBlank)?.let { put(UPSTREAM_SESSION_HEADER, it) }
        protocolVersion?.takeIf(String::isNotBlank)?.let { put(UPSTREAM_PROTOCOL_HEADER, it) }
    }

    fun isEmptySuccess(reply: CompactHttpReply): Boolean =
        reply.status == HttpStatus.ACCEPTED ||
            (reply.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS && reply.body.isBlank())

    fun extractJsonRpc(reply: CompactHttpReply, expectedId: JsonElement?): JsonObject? {
        val text = reply.body.trimStart()
        if (text.isEmpty()) return null
        return if (isSseBody(reply.contentType, text)) parseSseJsonRpc(reply.body, expectedId) else codec.parse(text)
    }

    private fun isHttpTransport(type: String?): Boolean = type == null || type == "http" || type == "sse"

    private fun isSseBody(contentType: String?, trimmedBody: String): Boolean =
        contentType.orEmpty().contains("text/event-stream", ignoreCase = true) ||
            trimmedBody.startsWith("event:") ||
            trimmedBody.startsWith(COMPACT_SSE_DATA_PREFIX)

    private fun parseSseJsonRpc(body: String, expectedId: JsonElement?): JsonObject? {
        val objects = body.lineSequence()
            .map(String::trim)
            .filter { it.startsWith(COMPACT_SSE_DATA_PREFIX) }
            .mapNotNull { codec.parse(it.removePrefix(COMPACT_SSE_DATA_PREFIX).trim()) }
            .toList()
        return objects.firstOrNull { expectedId != null && it["id"] == expectedId } ?: objects.lastOrNull()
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
