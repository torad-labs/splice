package splice.core.turn

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.util.JsonScalars
import splice.core.wire.ClaudeCodeToolChanges.FIELD_DEFINITION
import splice.core.wire.ClaudeCodeToolChanges.FIELD_TOOL
import splice.core.wire.ClaudeCodeToolChanges.TOOL_ADDITION
import splice.core.wire.ClaudeCodeToolChanges.TOOL_DEFINITION
import splice.core.wire.ClaudeCodeToolChanges.TOOL_REFERENCE
import splice.core.wire.ClaudeCodeToolChanges.TOOL_REMOVAL
import splice.core.wire.FIELD_TYPE
import splice.core.wire.ToolDefinition

/** Decoded changes are domain values; only their original blocks are sent over the wire. */
public object ToolChanges {
    private const val TOOL_TARGET_NAME = "name"

    public sealed class Change {
        public abstract val target: Target?
    }

    public data class Addition(override val target: Target) : Change()

    /** Passthrough also accepts a removal by the wrapper's own name, even without a typed target. */
    public data class Removal(override val target: Target?, val wrapperName: String?) : Change()

    /** Keep the original declaration intact for passthrough. Chat also uses a definition attached to a reference. */
    public sealed class Target {
        public abstract val name: String
        public abstract val rawDefinition: JsonObject?

        /** Project only when a dialect needs a typed declaration, tolerating malformed optional fields. */
        public fun inlineDefinition(): ToolDefinition? {
            val source = rawDefinition ?: return null
            return ToolDefinition(
                name = name,
                description = JsonScalars.str(source, "description"),
                inputSchema = source["input_schema"] as? JsonObject,
                strict = (source["strict"] as? JsonPrimitive)?.booleanOrNull,
                deferLoading = (source["defer_loading"] as? JsonPrimitive)?.booleanOrNull == true,
                type = JsonScalars.str(source, FIELD_TYPE),
                allowedCallers = (source["allowed_callers"] as? JsonArray)?.mapNotNull { JsonScalars.str(it) },
                inputExamples = source["input_examples"] as? JsonArray,
                eagerInputStreaming = (source["eager_input_streaming"] as? JsonPrimitive)?.booleanOrNull,
                cacheControl = source["cache_control"] as? JsonObject,
            )
        }
    }

    public data class Definition(override val name: String, override val rawDefinition: JsonObject) : Target()

    /** A wrapped reference names a tool via `name`; a bare ToolSearch result uses [splice.core.wire.UnknownBlock.loadedTool] instead. */
    public data class Reference(override val name: String, override val rawDefinition: JsonObject?) : Target()

    /** Read a change without deciding whether its message role or the destination admits it. */
    public fun decode(block: JsonObject): Change? {
        val wrapper = block[FIELD_TOOL] as? JsonObject ?: return null
        val name = JsonScalars.str(wrapper, TOOL_TARGET_NAME)
        val definition = wrapper[FIELD_DEFINITION] as? JsonObject
        val target = when (JsonScalars.str(wrapper, FIELD_TYPE)) {
            TOOL_DEFINITION -> definition?.let(::declaration)
            TOOL_REFERENCE -> name?.let { Reference(it, definition) }
            else -> null
        }
        return when (JsonScalars.str(block, FIELD_TYPE)) {
            TOOL_ADDITION -> target?.let(::Addition)
            TOOL_REMOVAL -> Removal(target, name)
            else -> null
        }
    }

    private fun declaration(source: JsonObject): Definition? {
        val name = JsonScalars.str(source, TOOL_TARGET_NAME) ?: return null
        return Definition(name, source)
    }
}
