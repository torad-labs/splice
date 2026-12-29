// NEW: the in-band half of SentKey.mask. A provider that echoes the key a request carried does it in a stream's error
// event as readily as in an HTTP body. The dialects read such an event with no credential in hand, for the person's
// line and for the log, so the key leaves the event here, where the attempt that sent it is still known.
package splice.upstream.failure

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

/** Masks the credential one attempt sent out of the failure events its own stream carried. */
public class FailureEventMask(private val sent: SentKey) {
    /** [event] with the key masked out of what it says about a failure, or [event] itself when it reports none. The
     *  `type` and `code` a reader classifies it by stay as sent, and so does an answer carried beside the error. */
    public fun masked(event: JsonObject): JsonObject {
        val response = event[RESPONSE_FIELD] as? JsonObject
        val failed = JsonScalars.str(event, "type") in FAILED_TYPES || reported(event) || reported(response)
        if (!failed) return event
        val own = event.mapValues { (name, value) -> field(name, value) }
        return JsonObject(if (response == null) own else own + (RESPONSE_FIELD to carried(response)))
    }

    private fun reported(holder: JsonObject?): Boolean = holder?.get(ERROR_EVENT).let { it != null && it != JsonNull }

    /** A `response.failed` keeps its whole response; only its error is about the failure. */
    private fun carried(response: JsonObject): JsonObject =
        JsonObject(response.mapValues { (name, value) -> if (name == ERROR_EVENT) text(value) else value })

    private fun field(name: String, value: JsonElement): JsonElement = if (name in CLASSIFIERS) value else text(value)

    private fun text(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { (name, inner) -> field(name, inner) })
        is JsonArray -> JsonArray(value.map(::text))
        is JsonPrimitive -> if (value.isString) JsonPrimitive(sent.mask(value.content)) else value
    }
}

private const val RESPONSE_FIELD = "response"

/** The events that report a failure in their own fields, with no error object (ResponsesReplies.error). */
private val FAILED_TYPES = setOf(ERROR_EVENT, "response.error", "response.failed")

private val CLASSIFIERS = setOf("type", "code")
