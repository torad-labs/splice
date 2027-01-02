// NEW: gateway Responses. The Responses dialect's side of a request a Responses client sent (splice.upstream
// .ResponsesRelay): the body goes on as the client wrote it, with `model` the id this provider's upstream runs, and
// the answer itself says how the response ended and what it cost (a stream's last event, or the whole response of a
// request that asked for no stream), read by the dialect's one usage reader
// (ResponsesHarvest.usageFrom), the reader a turn built from an Anthropic request is billed by.
package splice.dialect.responses

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.model.ModelCatalog
import splice.core.util.JsonScalars
import splice.dialect.responses.stream.ResponsesHarvest
import splice.upstream.RelayedEnd
import splice.upstream.ResponsesRelay
import splice.upstream.RoundBody

/** A Responses request as any Responses upstream takes it. A provider whose upstream reads headers of the client's
 *  own (codex) says which in a subclass; this one hands on none. */
public open class ResponsesNativeRelay(private val catalog: ModelCatalog) : ResponsesRelay {
    private val harvest = ResponsesHarvest()

    final override fun body(request: JsonObject): RoundBody {
        val asked = JsonScalars.str(request, RELAY_MODEL).orEmpty()
        return RoundBody.Tree(JsonObject(request + (RELAY_MODEL to JsonPrimitive(catalog.stripSuffixes(asked)))))
    }

    /** Requests that share a prompt cache are one conversation: the key a client sends so that its next request
     *  reads what this one wrote. */
    final override fun session(request: JsonObject): String? =
        JsonScalars.str(request, PROMPT_CACHE_KEY)?.takeIf { it.isNotBlank() }

    /** A response's last event carries the whole response, its usage included, whichever way it ended. */
    final override fun ended(event: JsonObject): RelayedEnd? {
        val type = JsonScalars.str(event, EVENT_TYPE)
        if (type !in LAST_EVENTS) return null
        return RelayedEnd(harvest.usageFrom(event[EVENT_RESPONSE] as? JsonObject), failed = type == RESPONSE_FAILED)
    }

    /** A response sent whole says how it ended in its `status`, and carries its usage as a last event's does. A
     *  body without one is not a response. */
    final override fun answered(response: JsonObject): RelayedEnd? {
        val status = JsonScalars.str(response, WHOLE_RESPONSE_STATUS) ?: return null
        return RelayedEnd(harvest.usageFrom(response), failed = status == WHOLE_RESPONSE_FAILED)
    }
}

private const val RELAY_MODEL = "model"
private const val PROMPT_CACHE_KEY = "prompt_cache_key"
private const val EVENT_TYPE = "type"
private const val EVENT_RESPONSE = "response"
private const val RESPONSE_FAILED = "response.failed"
private const val WHOLE_RESPONSE_STATUS = "status"
private const val WHOLE_RESPONSE_FAILED = "failed"
private val LAST_EVENTS = setOf("response.completed", "response.incomplete", RESPONSE_FAILED)
