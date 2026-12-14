// NEW: shared tool-argument JSON validator/parser for dialects (replaces duplicate parsers in Chat and Responses).
package splice.upstream.sse

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import splice.core.util.HandledFailures

/** Result of parsing accumulated tool-argument JSON at a terminal boundary. */
public sealed class ToolInputParse {
    public data class Valid(public val value: JsonElement) : ToolInputParse()
    public data class Invalid(public val reason: String) : ToolInputParse()
}

/** Parses tool-argument JSON once and reports empty or malformed input with the caller's failure operation label. */
public object ToolInputJson {
    private const val EMPTY_REASON = "empty arguments for an opened tool call"
    private const val MALFORMED_REASON = "malformed JSON"

    /** Returns [ToolInputParse.Valid] with the parsed element, or [ToolInputParse.Invalid] with the failure reason. */
    public fun parse(text: String, operation: String): ToolInputParse {
        if (text.isBlank()) return ToolInputParse.Invalid(EMPTY_REASON)
        return try {
            ToolInputParse.Valid(Json.parseToJsonElement(text))
        } catch (failure: SerializationException) {
            HandledFailures.record(operation, failure)
            ToolInputParse.Invalid(MALFORMED_REASON)
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record(operation, failure)
            ToolInputParse.Invalid(MALFORMED_REASON)
        }
    }

    /** Null when [text] is valid non-empty tool-argument JSON, else the failure reason. */
    public fun invalidReason(text: String, operation: String): String? =
        (parse(text, operation) as? ToolInputParse.Invalid)?.reason
}
