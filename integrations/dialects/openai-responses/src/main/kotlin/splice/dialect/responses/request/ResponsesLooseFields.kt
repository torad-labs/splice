package splice.dialect.responses.request

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.dialect.responses.reasoning.CONTEXT_ALL_TURNS
import splice.dialect.responses.reasoning.FIELD_CONTEXT
import splice.dialect.responses.reasoning.FIELD_EFFORT
import splice.dialect.responses.reasoning.FIELD_REASONING
import splice.dialect.responses.reasoning.FIELD_SUMMARY

/** OFF is a recognized choice, unlike an absent or unrecognized field. It sends no summary. */
internal enum class ResponsesSummary(val wire: String?) {
    OFF(null),
    AUTO("auto"),
    CONCISE("concise"),
    DETAILED("detailed"),
}

/** Client reasoning fields may be missing or have the wrong JSON shape. Try the next valid alias. */
internal class ResponsesLooseFields(private val effort: ResponsesEffort) {
    fun looseEffort(raw: JsonObject): String? =
        effort.normalize(JsonScalars.str(raw, FIELD_EFFORT))
            ?: effort.normalize(JsonScalars.str(raw, "reasoning_effort"))
            ?: systemEffort(raw)
            ?: effort.normalize(JsonScalars.str(raw["output_config"] as? JsonObject, FIELD_EFFORT))
            ?: effort.normalize(JsonScalars.str(raw["metadata"] as? JsonObject, FIELD_EFFORT))
            ?: effort.normalize(JsonScalars.str(raw[FIELD_REASONING] as? JsonObject, FIELD_EFFORT))

    /** The latest system override takes precedence over the initial output_config. */
    private fun systemEffort(raw: JsonObject): String? =
        (raw["messages"] as? JsonArray)?.asReversed()?.firstNotNullOfOrNull { element ->
            val message = element as? JsonObject
            if (JsonScalars.str(message, "role") == ResponsesContextMessage.CLIENT_ROLE) {
                effort.normalize(JsonScalars.str(message?.get("output_config") as? JsonObject, FIELD_EFFORT))
            } else {
                null
            }
        }

    fun requestedSummary(raw: JsonObject): ResponsesSummary? =
        summary(JsonScalars.str(raw[FIELD_REASONING] as? JsonObject, FIELD_SUMMARY))
            ?: summary(JsonScalars.str(raw, "reasoning_summary"))
            ?: summary(JsonScalars.str(raw["output_config"] as? JsonObject, "reasoning_summary"))

    fun summary(raw: String?): ResponsesSummary? = when (raw?.trim()?.lowercase()) {
        "auto" -> ResponsesSummary.AUTO
        "concise", "short", "brief" -> ResponsesSummary.CONCISE
        "detailed", "full", "verbose", "long" -> ResponsesSummary.DETAILED
        "none", "off", "false", "0" -> ResponsesSummary.OFF
        else -> null
    }

    fun reasoningContext(raw: JsonObject): String? =
        JsonScalars.str(raw[FIELD_REASONING] as? JsonObject, FIELD_CONTEXT)?.takeIf { it in SUPPORTED_CONTEXTS }
}

private val SUPPORTED_CONTEXTS = setOf("auto", "current_turn", CONTEXT_ALL_TURNS)
