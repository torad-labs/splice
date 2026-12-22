// PORT-OF: core/src/tools/registry.rs unsupported_tool_call_message @ rust-v0.179.0.
package splice.codemode.bridge.stream

import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CODE_MODE_TOOL_NAME
import splice.codemode.bridge.CODE_MODE_WAIT_TOOL_NAME
import splice.codemode.bridge.LEGACY_CODE_MODE_TOOL_NAME
import splice.core.util.JsonScalars

/** One call as the model sent it. It can name a tool the model was never given, `apply_patch` for one; that call is
 *  answered like any other, so the model reads its mistake and the turn goes on. */
internal class CodeModeOuterCall(private val item: JsonObject) {
    /** What the model reads when code mode does not have the tool it called, or null when it does. */
    fun unsupported(): String? {
        val name = JsonScalars.str(item, "name").orEmpty()
        val namespace = JsonScalars.str(item, "namespace").orEmpty().takeUnless { it == DEFAULT_NAMESPACE }.orEmpty()
        if (namespace.isEmpty() && name in OFFERED) return null
        val kind = if (JsonScalars.str(item, "type") == "function_call") "call" else "custom tool call"
        return "unsupported $kind: $namespace$name"
    }
}

private const val DEFAULT_NAMESPACE = "functions"
private val OFFERED = setOf(CODE_MODE_TOOL_NAME, CODE_MODE_WAIT_TOOL_NAME, LEGACY_CODE_MODE_TOOL_NAME)
