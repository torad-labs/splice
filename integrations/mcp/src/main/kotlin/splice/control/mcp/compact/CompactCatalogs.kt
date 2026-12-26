package splice.control.mcp.compact

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpReply
import java.util.concurrent.ConcurrentHashMap

/** A folded call must consult the same filtered catalog its caller could list. */
internal class CompactCatalogs(private val codec: JsonRpcCodec, private val projector: McpCompactProjector) {
    private data class Key(val server: String, val digest: String?)
    private val projections = ConcurrentHashMap<Key, ProjectedTools>()

    private fun key(call: CompactCall): Key = Key(call.name, call.entry.activeSurface?.policyDigest)

    operator fun get(call: CompactCall): ProjectedTools? = projections[key(call)]

    fun listing(call: CompactCall, id: JsonElement, rawReply: McpReply): McpReply {
        val result = rawReply.body?.let(codec::parse)?.get("result") as? JsonObject
        val rawTools = result?.get("tools") as? JsonArray ?: return rawReply
        val projected = projector.project(call.name, call.visible(rawTools))
        projections[key(call)] = projected
        val rewrittenResult = buildJsonObject {
            result.forEach { (k, v) -> if (k != "tools") put(k, v) }
            put("tools", projected.tools)
        }
        return McpReply(
            rawReply.status,
            codec.encode(codec.result(id, rewrittenResult)),
            rawReply.sessionId,
        )
    }
}
