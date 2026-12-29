package splice.control.mcp.compact

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpEntryNames
import splice.control.mcp.McpReply
import splice.control.mcp.McpToolSurface

internal sealed class CompactBackend {
    data object Hosted : CompactBackend()

    data class Http(val target: CompactHttpTarget) : CompactBackend()
}

/** The transport session may be shared. Cache only the projection, never the caller's evidence sink. */
internal class CompactCall(
    val backend: CompactBackend,
    val name: String,
    val sessionId: String?,
    val protocolVersion: String?,
    val entry: McpEntryNames,
) {
    val gate = entry.activeSurface?.let { McpToolSurface(name, it) }

    /** The same call in the session its last reply came from: a server gives its pages out in one session. */
    fun inSession(id: String?): CompactCall = CompactCall(backend, name, id ?: sessionId, protocolVersion, entry)

    // Hosted backends filter after their raw cache. HTTP has no such front.
    fun visible(tools: JsonArray): JsonArray =
        if (backend is CompactBackend.Http) gate?.visible(tools) ?: tools else tools

    fun httpRefusal(codec: JsonRpcCodec, message: JsonObject): McpReply? {
        if (gate == null || codec.method(message) != CALL_METHOD) return null
        val params = message["params"] as? JsonObject
        return gate.refusal(codec, message.getValue("id"), params?.get("name"))
    }
}

internal const val CALL_METHOD = "tools/call"
