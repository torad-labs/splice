package splice.control.mcp.compact

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpReply
import splice.control.mcp.RPC_SERVER_ERROR
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import java.util.concurrent.ConcurrentHashMap

private const val COMPACT_TOOLS = "tools"
private const val CURSOR = "cursor"
private const val NEXT_CURSOR = "nextCursor"

/** One page of a server's tools, asked for in the session of the page before it. */
internal fun interface CompactPage {
    suspend operator fun invoke(call: CompactCall, request: JsonObject): McpReply
}

/** A folded call must consult the same filtered catalog its caller could list. */
internal class CompactCatalogs(private val codec: JsonRpcCodec, private val projector: McpCompactProjector) {
    private data class Key(val server: String, val digest: String?)
    private val projections = ConcurrentHashMap<Key, ProjectedTools>()

    private fun key(call: CompactCall): Key = Key(call.name, call.entry.activeSurface?.policyDigest)

    operator fun get(call: CompactCall): ProjectedTools? = projections[key(call)]

    /** [request] answered with every page of the server's tools as one list: whether the list folds and what a folded
     *  call may name both depend on all of it, so the client never sees a page. */
    suspend fun listing(call: CompactCall, request: JsonObject, page: CompactPage): McpReply {
        val id = request.getValue("id")
        val tools = mutableListOf<JsonElement>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        var asking = call
        while (true) {
            val reply = page(asking, asked(request, cursor, cursors.size))
            val answer = reply.body?.let(codec::parse) ?: return reply
            val result = answer["result"] as? JsonObject
            val listed = result?.get(COMPACT_TOOLS) as? JsonArray
                ?: return reply.copy(body = codec.encode(codec.withId(answer, id)))
            tools.addAll(listed)
            cursor = JsonScalars.str(result, NEXT_CURSOR)?.ifEmpty { null }
                ?: return published(call, id, reply, result, tools)
            if (!cursors.add(cursor)) return repeated(id, call.name)
            asking = asking.inSession(reply.sessionId)
        }
    }

    /** [request] for the page at [cursor], under an id of its own past the first page. */
    private fun asked(request: JsonObject, cursor: String?, page: Int): JsonObject {
        val params = (request["params"] as? JsonObject).orEmpty() - CURSOR
        val placed = if (cursor == null) params else params + (CURSOR to JsonPrimitive(cursor))
        val message = JsonObject(request + ("params" to JsonObject(placed)))
        return if (page == 0) message else codec.withId(message, JsonPrimitive("compact-list-$page"))
    }

    private fun published(
        call: CompactCall,
        id: JsonElement,
        last: McpReply,
        result: JsonObject,
        tools: List<JsonElement>,
    ): McpReply {
        val projected = projector.project(call.name, call.visible(JsonArray(tools)))
        projections[key(call)] = projected
        val whole = JsonObject(result - NEXT_CURSOR + (COMPACT_TOOLS to projected.tools))
        return last.copy(body = codec.encode(codec.result(id, whole)))
    }

    private fun repeated(id: JsonElement, name: String): McpReply {
        val words = "MCP server '$name' gave the same tools/list cursor twice, so its list has no end"
        return McpReply(HttpStatus.OK, codec.encode(codec.error(id, RPC_SERVER_ERROR, words)))
    }
}
