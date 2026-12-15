package splice.app.cli.gym

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.turn.ToolPolicyParseResult
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyCodec
import java.nio.file.Files
import java.nio.file.Path

/** Translate CLI spelling once, then apply the same closed schema as enrollment and manifest policies. */
internal object GymPolicyOptions {
    private const val TOOL_FILE_FLAG = "--tool-policy-file"
    private const val ALLOW_TOOL_FLAG = "--allow-tool"
    private const val DENY_TOOL_FLAG = "--deny-tool"
    private const val BYTE_CAP_FLAG = "--max-tool-result-bytes"
    private const val CALL_MODE_FLAG = "--disallowed-call-mode"
    private const val STRIP_FLAG = "--strip-disallowed-from-request"

    // Limit supervisor file input to 64 KiB before parsing untrusted JSON.
    private const val FILE_LIMIT = 65_536
    const val COMPACT_FLAG = "--compact-tool-results"
    val repeatable = setOf(ALLOW_TOOL_FLAG, DENY_TOOL_FLAG)
    val names = repeatable + setOf(
        TOOL_FILE_FLAG,
        BYTE_CAP_FLAG,
        CALL_MODE_FLAG,
        STRIP_FLAG,
        COMPACT_FLAG,
    )

    fun policy(options: Map<String, List<String>>): ToolSurfacePolicy? {
        val flags = options.filterKeys { it in names }
        if (flags.isEmpty()) return null
        val file = flags[TOOL_FILE_FLAG]?.single()
        return if (file == null) {
            parse(inline(flags))
        } else {
            require(flags.size == 1) { "Cannot combine --tool-policy-file with inline tool policy options" }
            val bytes = Files.newInputStream(Path.of(file)).use { it.readNBytes(FILE_LIMIT + 1) }
            require(bytes.size <= FILE_LIMIT) { "Tool policy file exceeds 64 KiB" }
            validated(ToolSurfacePolicyCodec.parse(bytes.decodeToString(throwOnInvalidSequence = true)))
        }
    }

    private fun inline(flags: Map<String, List<String>>) = buildJsonObject {
        flags[ALLOW_TOOL_FLAG]?.let { put("allow_tools", JsonArray(it.map(::JsonPrimitive))) }
        flags[DENY_TOOL_FLAG]?.let { put("deny_tools", JsonArray(it.map(::JsonPrimitive))) }
        flags[BYTE_CAP_FLAG]?.single()?.let { raw ->
            val limit = raw.toIntOrNull()
            require(limit != null && limit.toString() == raw) { "Expected a canonical integer for $BYTE_CAP_FLAG" }
            put("max_tool_result_bytes", limit)
        }
        flags[CALL_MODE_FLAG]?.let { put("disallowed_call_mode", it.single()) }
        flags[STRIP_FLAG]?.let { put("strip_disallowed_from_request", boolean(it.single())) }
        flags[COMPACT_FLAG]?.let { put("compact_tool_results", boolean(it.single())) }
    }

    private fun boolean(text: String): Boolean =
        requireNotNull(text.toBooleanStrictOrNull()) { "Expected true or false for tool policy option" }

    fun parse(value: JsonElement?): ToolSurfacePolicy = validated(ToolSurfacePolicyCodec.parse(value))

    private fun validated(result: ToolPolicyParseResult): ToolSurfacePolicy {
        require(result is ToolPolicyParseResult.Valid) {
            (result as? ToolPolicyParseResult.Invalid)?.reason ?: "Invalid tool policy"
        }
        return result.policy
    }
}
