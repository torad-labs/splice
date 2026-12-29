// Always-on budgeted MCP projection endpoint (`/mcp/compact/{name}`). Reuses Splice's shared `McpHost` for hosted
// stdio servers and in-process modes (zero extra child processes) and proxies configured/registered HTTP MCP servers
// through `McpCompactHttpUpstream`, projecting `tools/list` via
// `McpCompactProjector` and dispatching `call_tool` / `describe_tool` transparently.
package splice.control.mcp.compact

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.control.mcp.GlobalMcpServers
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpEntryNames
import splice.control.mcp.McpHost
import splice.control.mcp.McpReply
import splice.control.mcp.RPC_INVALID_PARAMS
import splice.control.mcp.RPC_SERVER_ERROR
import splice.control.mcp.RpcKind
import splice.core.mcp.McpServerInput
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.HttpStatus

// why: JSON-RPC 2.0 invalid request code for malformed POST bodies.
private const val COMPACT_RPC_INVALID = -32600

private const val CALL_SHAPE = """call_tool requires {"tool":"<name>"} and, when given, "arguments" as an object"""

/** Serves `/mcp/compact/{name}` for both hosted stdio servers and configured/registered HTTP MCP servers. */
public class McpCompactHost internal constructor(
    private val host: McpHost,
    private val global: GlobalMcpServers,
    log: LogSink,
    transport: CompactHttpExchange = JdkCompactHttpExchange(),
) {
    private val codec = JsonRpcCodec()
    private val projector = McpCompactProjector()
    private val httpUpstream = McpCompactHttpUpstream(codec, log, host.requestTimeout, transport)
    private val projections = CompactCatalogs(codec, projector)

    public suspend fun post(
        name: String,
        sessionId: String?,
        body: String,
        protocolVersion: String? = null,
        entry: McpEntryNames = McpEntryNames(),
    ): McpReply {
        val msg = codec.parse(body)
            ?: return bad(HttpStatus.BAD_REQUEST, JsonPrimitive(0), COMPACT_RPC_INVALID, "not a JSON-RPC object")
        val kind = codec.kind(msg)
        val id = msg["id"] ?: JsonPrimitive(0)
        val backend = if (kind == RpcKind.INVALID) null else resolveBackend(name, entry)
        return when {
            kind == RpcKind.INVALID -> bad(HttpStatus.BAD_REQUEST, id, COMPACT_RPC_INVALID, "invalid JSON-RPC")
            backend == null ->
                bad(HttpStatus.NOT_FOUND, id, RPC_SERVER_ERROR, "server '$name' is not available on compact MCP")
            else -> {
                val call = CompactCall(backend, name, sessionId, protocolVersion, entry)
                routeMessage(call, kind, body, msg)
            }
        }
    }

    public suspend fun endSession(name: String, sessionId: String?): Boolean {
        val hostedEnded = host.endSession(name, sessionId)
        val target = resolveHttpTarget(name)
        val httpEnded = if (target != null) httpUpstream.endSession(target, sessionId) else false
        return hostedEnded || httpEnded
    }

    private suspend fun routeMessage(call: CompactCall, kind: RpcKind, body: String, msg: JsonObject): McpReply {
        if (kind != RpcKind.REQUEST) {
            // A call without an id is not a compact request. Never proxy it as an unchecked notification.
            if (call.gate != null && codec.method(msg) == CALL_METHOD) return McpReply(HttpStatus.ACCEPTED, null)
            return dispatchRaw(call, body, msg)
        }
        return when (codec.method(msg)) {
            "initialize" -> handleInitialize(call, body, msg)
            "tools/list" -> handleToolsList(call, msg)
            CALL_METHOD -> handleToolsCall(call, body, msg)
            else -> dispatchRaw(call, body, msg)
        }
    }

    private fun resolveBackend(name: String, entry: McpEntryNames): CompactBackend? {
        if (host.answeredHere(name, entry.head, entry.caller)) return CompactBackend.Hosted
        val inputs = global.inputs()
        return if (host.sharing.hostedSpec(inputs, name) != null) {
            CompactBackend.Hosted
        } else {
            resolveHttpTarget(name, inputs)?.let(CompactBackend::Http)
        }
    }

    private fun resolveHttpTarget(
        name: String,
        inputs: List<splice.core.mcp.McpServerInput> = global.inputs(),
    ): CompactHttpTarget? {
        val obj = inputs.firstOrNull { it.name == name }?.entry as? JsonObject ?: return null
        return httpUpstream.resolveTarget(name, obj)
    }

    private suspend fun handleInitialize(call: CompactCall, body: String, msg: JsonObject): McpReply =
        when (val backend = call.backend) {
            CompactBackend.Hosted -> host.post(call.name, call.sessionId, body, null, call.entry)
            is CompactBackend.Http -> httpUpstream.initialize(backend.target, msg)
        }

    private suspend fun handleToolsList(call: CompactCall, msg: JsonObject): McpReply =
        projections.listing(call, msg) { asked, page -> dispatchRaw(asked, codec.encode(page), page) }

    private suspend fun handleToolsCall(call: CompactCall, body: String, msg: JsonObject): McpReply {
        val id = msg.getValue("id")
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        val tool = JsonScalars.strIfString(params["name"])
        val target = (params["arguments"] as? JsonObject)?.get("tool")
        val wrapper = tool == COMPACT_DISPATCH_TOOL || tool == COMPACT_DESCRIBE_TOOL
        if (call.gate != null) {
            if (tool.isBlank()) return bad(HttpStatus.OK, id, RPC_INVALID_PARAMS, "Expected a nonblank tool name")
            if (wrapper && JsonScalars.strIfString(target).isBlank()) {
                return bad(HttpStatus.OK, id, RPC_INVALID_PARAMS, "$tool requires a nonblank arguments.tool")
            }
        }
        return if (wrapper) {
            call.gate?.refusal(codec, id, target, describe = tool == COMPACT_DESCRIBE_TOOL)
                ?: projectCall(call, body, msg, params)
        } else {
            dispatchRaw(call, body, msg)
        }
    }

    private suspend fun projectCall(
        call: CompactCall,
        body: String,
        msg: JsonObject,
        params: JsonObject,
    ): McpReply {
        val id = msg.getValue("id")
        val tool = JsonScalars.str(params, "name")
        val projected = ensureProjection(call)
        return when {
            projected == null -> bad(
                HttpStatus.SERVICE_UNAVAILABLE,
                id,
                RPC_SERVER_ERROR,
                "could not load tool catalog for '${call.name}'",
            )
            !projected.folded && tool in projected.catalog -> dispatchRaw(call, body, msg)
            tool == COMPACT_DESCRIBE_TOOL -> answerDescribe(call, id, params, projected)
            else -> dispatchFoldedCall(call, msg, params, projected)
        }
    }

    private fun answerDescribe(
        call: CompactCall,
        id: JsonElement,
        params: JsonObject,
        projected: ProjectedTools,
    ): McpReply {
        val wanted = JsonScalars.str(params["arguments"] as? JsonObject, "tool")
        val desc = projector.describeToolResult(call.name, wanted, projected.catalog)
        return McpReply(HttpStatus.OK, codec.encode(codec.result(id, desc)), call.sessionId)
    }

    private suspend fun dispatchFoldedCall(
        call: CompactCall,
        msg: JsonObject,
        params: JsonObject,
        projected: ProjectedTools,
    ): McpReply {
        val id = msg.getValue("id")
        val unwrapped = projector.unwrapCallTool(params)
            ?: return bad(HttpStatus.OK, id, RPC_INVALID_PARAMS, CALL_SHAPE)
        if (unwrapped.toolName !in projected.catalog) {
            val errResult = projector.unknownToolResult(call.name, unwrapped.toolName, projected.catalog)
            return McpReply(HttpStatus.OK, codec.encode(codec.result(id, errResult)), call.sessionId)
        }
        // Only the wrapper is taken off: `_meta` carries the client's progress token and the id its call is known by.
        val named = mapOf("name" to JsonPrimitive(unwrapped.toolName), "arguments" to unwrapped.arguments)
        val forwarded = JsonObject(msg + ("params" to JsonObject(params + named)))
        return dispatchRaw(call, codec.encode(forwarded), forwarded)
    }

    private suspend fun ensureProjection(call: CompactCall): ProjectedTools? {
        projections[call]?.let { return it }
        val listReq = codec.request(JsonPrimitive("compact-list"), "tools/list", JsonObject(emptyMap()))
        val reply = handleToolsList(call, listReq)
        return if (reply.status == HttpStatus.OK) projections[call] else null
    }

    private suspend fun dispatchRaw(call: CompactCall, body: String, msg: JsonObject): McpReply =
        when (val backend = call.backend) {
            CompactBackend.Hosted -> host.post(call.name, call.sessionId, body, call.protocolVersion, call.entry)
            is CompactBackend.Http -> call.httpRefusal(codec, msg)
                ?: httpUpstream.forward(backend.target, call.sessionId, call.protocolVersion, msg)
        }

    private fun bad(status: Int, id: JsonElement, code: Int, message: String): McpReply =
        McpReply(status, codec.encode(codec.error(id, code, message)))
}
