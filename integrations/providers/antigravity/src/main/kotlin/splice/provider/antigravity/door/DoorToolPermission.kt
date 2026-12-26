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
        mcpApplied && call != null && authorized(call, registeredTools)

    private fun authorized(call: JsonObject, registeredTools: Set<String>): Boolean {
        if (!matchesBridgeServer(call)) return false
        val name = JsonScalars.str(call, "name") ?: return false
        val tool = when {
            name == "call_mcp_tool" -> wrappedTool(call)
            name.startsWith(CHAT_MCP_TOOL_PREFIX) && hasAllowedKind(call) -> name.removePrefix(CHAT_MCP_TOOL_PREFIX)
            else -> null
        }
        return !tool.isNullOrEmpty() && tool in registeredTools
    }

    /** agy also emits a generic execute card. Its title is display text, never authority. */
    private fun wrappedTool(call: JsonObject): String? {
        if (JsonScalars.str(call, "kind") != "execute") return null
        val input = call["rawInput"] as? JsonObject ?: return null
        if (call["args"] != input || JsonScalars.str(input, "ServerName") != CHAT_MCP_SERVER) return null
        return JsonScalars.str(input, "ToolName")
    }

    private fun hasAllowedKind(call: JsonObject): Boolean {
        val kind = JsonScalars.str(call, "kind")
        return kind == null || kind == PERMISSION_MCP_KIND
    }

    private fun matchesBridgeServer(call: JsonObject): Boolean {
        val meta = call["_meta"] as? JsonObject
        return listOfNotNull(call, meta).all { row ->
            listOfNotNull(row["serverName"], row["mcpServer"]).all { JsonScalars.str(it) == CHAT_MCP_SERVER }
        }
    }

    private fun rejectOption(options: List<JsonObject>): JsonObject? =
        options.firstOrNull { JsonScalars.str(it, "kind") == PERMISSION_REJECT_ONCE }
            ?: options.firstOrNull { JsonScalars.str(it, "kind")?.startsWith(PERMISSION_REJECT) == true }
}

private const val PERMISSION_ALLOW_ONCE = "allow_once"
private const val PERMISSION_REJECT = "reject"
private const val PERMISSION_REJECT_ONCE = "reject_once"
private const val PERMISSION_MCP_KIND = "other"
