package splice.core.turn

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.perf.InputDigest
import splice.core.util.JsonScalars

public sealed class ToolPolicyParseResult {
    public data class Valid(public val policy: ToolSurfacePolicy) : ToolPolicyParseResult()
    public data class Invalid(public val reason: String) : ToolPolicyParseResult()
}

/** The closed policy dialect shared by management, the supervisor and policy files. */
public object ToolSurfacePolicyCodec {
    private const val ALLOW_TOOLS = "allow_tools"
    private const val DENY = "deny_tools"
    private const val STRIP = "strip_disallowed_from_request"
    private const val CAP = "max_tool_result_bytes"
    private const val COMPACT = "compact_tool_results"
    private const val CALL_MODE = "disallowed_call_mode"

    // Bound a single text result to 16 MiB, including any omission marker.
    private const val TOOL_RESULT_LIMIT = 16_777_216

    // Cap the number of predicates tried for any declaration or call.
    private const val MAX_PATTERNS = 512

    // Bound the longest candidate run a glob can retry at each name position.
    private const val MAX_LENGTH = 256
    private val fields = setOf(ALLOW_TOOLS, DENY, STRIP, CAP, COMPACT, CALL_MODE)

    public fun parse(text: String): ToolPolicyParseResult = parse(JsonScalars.strictObjectOrNull(Json, text))

    /** Nested objects come from a strict parse of their enclosing document, never a last-key-wins reader. */
    public fun parse(value: JsonElement?): ToolPolicyParseResult {
        val body = value as? JsonObject ?: return ToolPolicyParseResult.Invalid("Expected a strict tool policy object")
        val issue = issue(body)
        return if (issue == null) ToolPolicyParseResult.Valid(policy(body)) else ToolPolicyParseResult.Invalid(issue)
    }

    private fun issue(body: JsonObject): String? = when {
        !fields.containsAll(body.keys) -> "Unknown tool policy field"
        body[ALLOW_TOOLS] != JsonNull && !patterns(body[ALLOW_TOOLS]) -> "Invalid allow_tools"
        !patterns(body[DENY]) -> "Invalid deny_tools"
        CALL_MODE in body && mode(body) == null -> "Expected disallowed_call_mode refuse or return_tool_error"
        else -> scalarIssue(body)
    }

    private fun scalarIssue(body: JsonObject): String? = when {
        STRIP in body && flag(body[STRIP]) == null -> "Expected boolean strip_disallowed_from_request"
        COMPACT in body && flag(body[COMPACT]) == null -> "Expected boolean compact_tool_results"
        CAP in body && cap(body) == null -> "Expected max_tool_result_bytes in 1..$TOOL_RESULT_LIMIT"
        else -> null
    }

    private fun policy(body: JsonObject): ToolSurfacePolicy = ToolSurfacePolicy(
        allowTools = (body[ALLOW_TOOLS] as? JsonArray)?.map(JsonScalars::strIfString),
        denyTools = (body[DENY] as? JsonArray)?.map(JsonScalars::strIfString).orEmpty(),
        stripDisallowedFromRequest = flag(body[STRIP]) ?: true,
        maxToolResultBytes = cap(body),
        compactToolResults = flag(body[COMPACT]) ?: false,
        disallowedCallMode = mode(body) ?: DisallowedToolCallMode.REFUSE,
    )

    private fun patterns(value: JsonElement?): Boolean = when (value) {
        null -> true
        is JsonArray -> value.size <= MAX_PATTERNS && value.all { pattern(JsonScalars.strIfString(it)) }
        is JsonObject, is JsonPrimitive -> false
    }

    private fun pattern(value: String): Boolean =
        value.length <= MAX_LENGTH && value.isNotBlank() && validCharacters(value)

    private fun validCharacters(value: String): Boolean =
        value.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(value)

    private fun flag(value: JsonElement?): Boolean? =
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

    private fun cap(body: JsonObject): Int? {
        val raw = body[CAP] as? JsonPrimitive ?: return null
        return JsonScalars.int(body, CAP)?.takeIf { !raw.isString && it in 1..TOOL_RESULT_LIMIT }
    }

    private fun mode(body: JsonObject): DisallowedToolCallMode? =
        DisallowedToolCallMode.entries.find { it.name.lowercase() == JsonScalars.strIfString(body[CALL_MODE]) }

    public fun toJsonObject(policy: ToolSurfacePolicy): JsonObject = buildJsonObject {
        put(ALLOW_TOOLS, policy.allowTools?.let { JsonArray(it.map(::JsonPrimitive)) } ?: JsonNull)
        put(DENY, JsonArray(policy.denyTools.map(::JsonPrimitive)))
        put(STRIP, policy.stripDisallowedFromRequest)
        policy.maxToolResultBytes?.let { put(CAP, it) }
        put(COMPACT, policy.compactToolResults)
        put(CALL_MODE, policy.disallowedCallMode.name.lowercase())
    }

    public fun digest(policy: ToolSurfacePolicy): String {
        val canonical = policy.copy(
            allowTools = policy.allowTools?.distinct()?.sorted(),
            denyTools = policy.denyTools.distinct().sorted(),
        )
        return InputDigest.hex(toJsonObject(canonical))
    }

    public fun intersect(a: ToolSurfaceRules, b: ToolSurfaceRules): ToolSurfaceRules = JointToolRules(a, b)
}
