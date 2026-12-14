// PORT-OF: ResponsesStreamTranslator.kt @ f875801 — invariants unchanged: the stateless frame
// readers (index keys, scalar coercion, the two terminal-object predicates) and the shared
// wire-field vocabulary the reducer and fold files dispatch on.
package splice.dialect.responses.stream

import splice.core.turn.ModelTextPicker
import splice.upstream.sse.ToolInputJson

// Shared wire-field vocabulary — internal so the reducer and the two fold files read one source
// instead of copying the literals.
internal const val OUTPUT_INDEX = "output_index"
internal const val DELTA = "delta"
internal const val TOOL_SEARCH_CALL = "tool_search_call"

// Leave the positive int space for message/tool output_index; reasoning lives above.
private const val REASONING_KEY_BASE = 1_000_000

/**
 * The stateless frame readers: index keys, scalar coercion and the two terminal-object predicates.
 */
internal class ResponsesFrameParse {

    /** Leave the positive int space for message/tool output_index; reasoning lives above. */
    fun reasoningKey(outputIndex: Int): Int = REASONING_KEY_BASE + outputIndex

    /** CX-01: null when [text] is valid non-empty tool-argument JSON, else the reason. */
    fun invalidToolArgsReason(text: String): String? =
        ToolInputJson.invalidReason(text, "responses.tool_args_json")

    /**
     * The terminal object's text replaces the streamed buffer when the stream produced nothing, or
     * when it produced only weak "no model text returned" filler that the harvested text improves on.
     */
    fun shouldPreferHarvestedText(current: CharSequence, harvested: String): Boolean {
        if (harvested.isEmpty()) return false
        return current.isEmpty() ||
            (ModelTextPicker.isWeakSummaryText(current.toString()) && !ModelTextPicker.isWeakSummaryText(harvested))
    }
}
