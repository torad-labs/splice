// NEW: the JSON schema a client asks its answer to follow, on a chat backend. The dialect used to drop it without a
// word, so a client that asked for JSON got prose. Anthropic carries it in `output_config.format`, or in the older
// top-level `output_format`; Chat Completions calls the same contract `response_format`. The schema goes as the client
// wrote it and `strict` is left out: strict holds only over each vendor's own subset of JSON Schema, and this dialect
// serves vendors whose subset nobody has stated here. A backend that takes no json_schema answers with its own error.
package splice.dialect.chat

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.failure.RequestFeature
import splice.core.util.JsonScalars
import splice.upstream.RequestRefusal

private const val JSON_SCHEMA = "json_schema"
private const val SCHEMA = "schema"

internal class ChatOutputFormat {

    /** The refusal for a format that is not a json_schema holding a schema object; null for any other request. */
    fun refusal(raw: JsonObject): RequestRefusal? = asked(raw)?.takeIf { schemaOf(it) == null }?.let {
        RequestRefusal(FailureCause.Splice.Declined(Decline.Untranslatable(RequestFeature.OUTPUT_FORMAT)))
    }

    /** The `response_format` for the schema [raw] asks for, or null when it asks for none. */
    fun responseFormat(raw: JsonObject): JsonObject? {
        val format = asked(raw) ?: return null
        val schema = schemaOf(format) ?: return null
        return buildJsonObject {
            put("type", JSON_SCHEMA)
            putJsonObject(JSON_SCHEMA) {
                put("name", JsonScalars.str(format as? JsonObject, "name") ?: "structured_output")
                put(SCHEMA, schema)
            }
        }
    }

    private fun asked(raw: JsonObject): JsonElement? =
        ((raw["output_config"] as? JsonObject)?.get("format") ?: raw["output_format"])?.takeUnless { it is JsonNull }

    private fun schemaOf(format: JsonElement): JsonObject? =
        (format as? JsonObject)?.takeIf { JsonScalars.str(it, "type") == JSON_SCHEMA }?.get(SCHEMA) as? JsonObject
}
