package splice.core.wire

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** Claude Code's system-message tool changes. Each dialect decides which changes its upstream can read. */
public object ClaudeCodeToolChanges {
    public const val CHANGE_ROLE: String = "system"
    public const val TOOL_ADDITION: String = "tool_addition"
    public const val TOOL_REMOVAL: String = "tool_removal"
    public const val TOOL_REFERENCE: String = "tool_reference"
    public const val TOOL_DEFINITION: String = "tool_definition"
    public const val FIELD_TOOL: String = "tool"
    public const val FIELD_DEFINITION: String = "definition"

    public fun carriesChanges(message: JsonObject): Boolean = JsonScalars.str(message, "role") == CHANGE_ROLE
}
