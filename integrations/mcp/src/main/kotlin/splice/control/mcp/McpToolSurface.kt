package splice.control.mcp

import io.ktor.http.Headers
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.client.mcp.MCP_HEAD_HEADER
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.client.SESSION_HEADER
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus

// JSON-RPC server error reserved for a tool unavailable under the session policy.
private const val POLICY_DENIED = -32003

// JSON-RPC 2.0 invalid params, not a denied tool invocation.
internal const val RPC_INVALID_PARAMS = -32602

/** Resolve a trusted launch binding. The MCP transport's resumable session id is deliberately not an input. */
public fun interface McpPolicyLookup {
    public fun resolve(sessionId: String?, launchOwner: String?, head: String?): ActiveToolSurface?

    public fun resolve(
        sessionId: String?,
        launchOwner: String?,
        head: String?,
        server: String?,
    ): ActiveToolSurface? = resolve(sessionId, launchOwner, head)

    public fun forRequest(
        headers: Headers,
        peerSession: String? = null,
        server: String? = null,
    ): ActiveToolSurface? {
        val sessions = listOfNotNull(peerSession, headers[LocalLaunchHeaders.SPLICE_SESSION], headers[SESSION_HEADER])
        return sessions.firstNotNullOfOrNull {
            resolve(it, headers[LAUNCH_OWNER_HEADER], headers[MCP_HEAD_HEADER], server)
        }
    }
}

/** Per-request view of a server. Neither the cached child answer nor the transport session owns this policy. */
internal class McpToolSurface(private val server: String, private val active: ActiveToolSurface) {
    private fun allowed(name: String): Boolean = name.isNotBlank() && active.policy.isMcpToolAllowed(server, name)

    fun visible(tools: JsonArray): JsonArray = JsonArray(
        tools.filter { allowed(JsonScalars.strIfString((it as? JsonObject)?.get("name"))) },
    )

    fun listing(answer: JsonObject): JsonObject {
        val result = answer["result"] as? JsonObject ?: return answer
        val tools = result["tools"] as? JsonArray ?: return answer
        return JsonObject(answer + ("result" to JsonObject(result + ("tools" to visible(tools)))))
    }

    fun refusal(codec: JsonRpcCodec, id: JsonElement, tool: JsonElement?, describe: Boolean = false): McpReply? {
        val name = JsonScalars.strIfString(tool)
        if (name.isBlank()) {
            val error = codec.error(id, RPC_INVALID_PARAMS, "Expected a nonblank tool name")
            return McpReply(HttpStatus.OK, codec.encode(error))
        }
        if (allowed(name)) return null
        if (!describe) active.events?.onDisallowedToolCall(DisallowedToolCallMode.REFUSE)
        val why = "Tool '$name' on MCP server '$server' is disallowed by active session tool-surface policy"
        return McpReply(HttpStatus.OK, codec.encode(codec.error(id, POLICY_DENIED, why)))
    }
}
