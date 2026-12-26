// NEW: what a Responses turn runs without, because splice does not know it: a top-level field (SourceFields), or the
// value of one of four optional hints. None of them reaches the wire (ResponsesRequestControls.wire,
// ResponsesLooseFields), so naming them here is all it takes for the turn to run and the person to be told.
package splice.dialect.responses.admission

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import splice.core.parse.AnthropicTurnBody
import splice.core.parse.SourceFields
import splice.core.util.JsonScalars
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesServiceTierSupport
import splice.dialect.responses.reasoning.FIELD_CONTEXT
import splice.dialect.responses.reasoning.FIELD_REASONING
import splice.dialect.responses.request.ResponsesCacheHints
import splice.dialect.responses.request.ResponsesSourceToolDefinitions
import splice.dialect.responses.request.supportedContexts

/** The fields of a request, and the hints whose value splice does not know, that the turn runs without. */
internal class ResponsesLeftOut(private val quirks: ResponsesQuirks) {
    private val fields = SourceFields()

    fun of(body: AnthropicTurnBody): List<String> = fields.unknown(body.raw) + listOfNotNull(
        ROOT_CACHE_CONTROL.takeUnless { ResponsesCacheHints.accepts(body.raw[it]) },
        TOOL_CACHE_CONTROL.takeUnless {
            ResponsesSourceToolDefinitions.offered(body.typed).all { ResponsesCacheHints.accepts(it.cacheControl) }
        },
        REASONING_CONTEXT.takeIf { unknownContext(body.raw) },
        SOURCE_REQUEST_SERVICE_TIER.takeIf { unknownTier(body.raw) },
    )

    /** What [raw] sets [key] to: a null asks for nothing. */
    private fun present(raw: JsonObject?, key: String): JsonElement? = raw?.get(key)?.takeUnless { it is JsonNull }

    private fun unknownContext(raw: JsonObject): Boolean {
        val context = present(raw[FIELD_REASONING] as? JsonObject, FIELD_CONTEXT) ?: return false
        return JsonScalars.str(context) !in supportedContexts
    }

    /** A provider with no tiers refuses the field instead: there it is known, and cannot be carried. */
    private fun unknownTier(raw: JsonObject): Boolean {
        if (quirks.request.serviceTier != ResponsesServiceTierSupport.OPENAI) return false
        val tier = present(raw, SOURCE_REQUEST_SERVICE_TIER) ?: return false
        return JsonScalars.str(tier) !in sourceServiceTiers
    }
}

private const val ROOT_CACHE_CONTROL = "cache_control"
private const val TOOL_CACHE_CONTROL = "tools.cache_control"
private const val REASONING_CONTEXT = "reasoning.context"
