package splice.core.turn

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public enum class DisallowedToolCallMode {
    @SerialName("refuse")
    REFUSE,

    @SerialName("return_tool_error")
    RETURN_TOOL_ERROR,
}

/** Runtime rules can be stricter than any one serializable policy: two glob languages
 * must both match, not merely share some pattern strings. */
public interface ToolSurfaceRules {
    public val restrictsTools: Boolean
    public val stripDisallowedFromRequest: Boolean
    public val maxToolResultBytes: Int?
    public val compactToolResults: Boolean
    public val disallowedCallMode: DisallowedToolCallMode
    public fun isToolAllowed(toolName: String): Boolean
    public fun isMcpToolAllowed(serverName: String, bareToolName: String): Boolean

    public val resultCompactor: ToolResultCompactor?
        get() = if (compactToolResults || maxToolResultBytes != null) ToolResultCompactor else null
}

/** A missing allowlist is unrestricted. An explicit empty allowlist denies every tool. */
@Serializable
public data class ToolSurfacePolicy(
    @SerialName("allow_tools") public val allowTools: List<String>? = null,
    @SerialName("deny_tools") public val denyTools: List<String> = emptyList(),
    @SerialName("strip_disallowed_from_request") override val stripDisallowedFromRequest: Boolean = true,
    @SerialName("max_tool_result_bytes") override val maxToolResultBytes: Int? = null,
    @SerialName("compact_tool_results") override val compactToolResults: Boolean = false,
    @SerialName("disallowed_call_mode")
    override val disallowedCallMode: DisallowedToolCallMode = DisallowedToolCallMode.REFUSE,
) : ToolSurfaceRules {
    override val restrictsTools: Boolean
        get() = allowTools != null || denyTools.isNotEmpty()

    override fun isToolAllowed(toolName: String): Boolean = allowed(toolName, toolName)

    override fun isMcpToolAllowed(serverName: String, bareToolName: String): Boolean =
        allowed(McpQualifiedName.name(serverName, bareToolName), "mcp__${serverName}__$bareToolName")

    private fun allowed(name: String, raw: String): Boolean =
        denyTools.none { ToolGlob.matches(it, name, raw) } &&
            allowTools?.any { ToolGlob.matches(it, name, raw) } != false
}

internal class JointToolRules(private val a: ToolSurfaceRules, private val b: ToolSurfaceRules) : ToolSurfaceRules {
    override val restrictsTools: Boolean = a.restrictsTools || b.restrictsTools
    override val stripDisallowedFromRequest = a.stripDisallowedFromRequest || b.stripDisallowedFromRequest
    override val maxToolResultBytes = listOfNotNull(a.maxToolResultBytes, b.maxToolResultBytes).minOrNull()
    override val compactToolResults = a.compactToolResults || b.compactToolResults
    override val disallowedCallMode = if (a.disallowedCallMode == b.disallowedCallMode) {
        a.disallowedCallMode
    } else {
        DisallowedToolCallMode.REFUSE
    }

    override fun isToolAllowed(toolName: String): Boolean = a.isToolAllowed(toolName) && b.isToolAllowed(toolName)

    override fun isMcpToolAllowed(serverName: String, bareToolName: String): Boolean =
        a.isMcpToolAllowed(serverName, bareToolName) && b.isMcpToolAllowed(serverName, bareToolName)
}
