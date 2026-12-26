package splice.dialect.responses.reasoning

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.wire.AnthropicRequest
import splice.dialect.responses.ResponsesLiteShape
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.request.BuildOptions
import splice.dialect.responses.request.ResponsesEffort
import splice.dialect.responses.request.ResponsesLooseFields
import splice.dialect.responses.request.ResponsesSummary

/** A missing effort omits the block; the explicit effort "none" still goes on the wire. */
internal class ResolvedReasoning(
    val effort: String?,
    summary: ResponsesSummary?,
    context: String?,
    delivery: String?,
) {
    val sentSummary: String? = summary?.wire

    val block: JsonObject? = effort?.let { level ->
        buildJsonObject {
            put(FIELD_EFFORT, level)
            sentSummary?.let { mode -> put(FIELD_SUMMARY, mode) }
            context?.let { value -> put(FIELD_CONTEXT, value) }
        }
    }

    val streamOptions: JsonObject? = if (sentSummary != null && delivery != null) {
        buildJsonObject { put("reasoning_summary_delivery", delivery) }
    } else {
        null
    }
}

internal class ResponsesReasoningKnobs(private val quirks: ResponsesQuirks) {
    private val effortRules = ResponsesEffort(quirks.reasoning)
    private val looseFields = ResponsesLooseFields(effortRules)
    private val liteShape = ResponsesLiteShape(quirks)

    /** Compactions use the same decision as every other turn so the prompt-cache prefix stays warm. */
    fun resolve(body: AnthropicRequest, raw: JsonObject, opts: BuildOptions): ResolvedReasoning {
        val effort = effortRules.resolve(looseFields.looseEffort(raw), body.thinking, opts)
        return ResolvedReasoning(
            effort = effort,
            summary = if (effort == null) null else resolveSummary(raw, opts),
            context = if (liteShape.isLite(opts)) CONTEXT_ALL_TURNS else looseFields.reasoningContext(raw),
            delivery = quirks.reasoning.summaryDelivery,
        )
    }

    private fun resolveSummary(raw: JsonObject, opts: BuildOptions): ResponsesSummary? = when {
        !quirks.reasoning.supportsSummary -> null
        quirks.reasoning.summaryRejectModelRegex?.containsMatchIn(opts.models.upstream) == true -> null
        opts.reasoning.display.isOff -> ResponsesSummary.OFF
        // Visibility floors every recognized request mode to detailed, but respects the operator's own mode.
        looseFields.requestedSummary(raw) != null -> ResponsesSummary.DETAILED
        else -> looseFields.summary(opts.reasoning.summary) ?: ResponsesSummary.DETAILED
    }
}

internal const val FIELD_EFFORT = "effort"
internal const val FIELD_SUMMARY = "summary"
internal const val FIELD_REASONING = "reasoning"
internal const val FIELD_CONTEXT = "context"
internal const val CONTEXT_ALL_TURNS = "all_turns"
