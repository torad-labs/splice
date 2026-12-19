// Strict permission gate for Desktop Chat door sessions on `agy acp`.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** Strict permission gate for Desktop Chat door sessions on `agy acp`: only registered tools originating from our
 *  applied virtual loopback MCP server (`mcp_chat_<tool>`) may be approved, and only via a one-time allow option. */
internal class DoorToolPermission(private val mcpApplied: Boolean) {
    /** Returns the `optionId` to answer `session/request_permission` with, or null to cancel/decline. */
    fun decide(params: JsonObject, registeredTools: Set<String>): String? {
        val options = (params["options"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val call = params["toolCall"] as? JsonObject
        val allowOnce = if (isAuthorizedBridgedCall(call, registeredTools)) {
            options.firstOrNull { JsonScalars.str(it, "kind") == PERMISSION_ALLOW_ONCE }
        } else {
            null
        }
        val pick = allowOnce ?: rejectOption(options)
        return JsonScalars.str(pick, "optionId")
    }

    private fun isAuthorizedBridgedCall(call: JsonObject?, registeredTools: Set<String>): Boolean =
        mcpApplied &&
            call != null &&
            hasAllowedKind(call) &&
            matchesBridgeServer(call) &&
            registeredToolName(call, registeredTools) != null

    private fun hasAllowedKind(call: JsonObject): Boolean {
        val kind = JsonScalars.str(call, "kind")
        return kind == null || kind == PERMISSION_MCP_KIND
    }

    private fun matchesBridgeServer(call: JsonObject): Boolean {
        val server = explicitServer(call)
        return server == null || server == CHAT_MCP_SERVER
    }

    private fun registeredToolName(call: JsonObject, registeredTools: Set<String>): String? {
        val name = JsonScalars.str(call, "name") ?: return null
        if (!name.startsWith(CHAT_MCP_TOOL_PREFIX)) return null
        val toolName = name.removePrefix(CHAT_MCP_TOOL_PREFIX)
        return toolName.takeIf { it.isNotEmpty() && it in registeredTools }
    }

    private fun explicitServer(call: JsonObject): String? {
        val meta = call["_meta"] as? JsonObject
        return JsonScalars.str(call, "serverName")
            ?: JsonScalars.str(call, "mcpServer")
            ?: JsonScalars.str(meta, "serverName")
            ?: JsonScalars.str(meta, "mcpServer")
    }

    private fun rejectOption(options: List<JsonObject>): JsonObject? =
        options.firstOrNull { JsonScalars.str(it, "kind") == PERMISSION_REJECT_ONCE }
            ?: options.firstOrNull { JsonScalars.str(it, "kind")?.startsWith(PERMISSION_REJECT) == true }
}

private const val PERMISSION_ALLOW_ONCE = "allow_once"
private const val PERMISSION_REJECT = "reject"
private const val PERMISSION_REJECT_ONCE = "reject_once"
private const val PERMISSION_MCP_KIND = "other"
