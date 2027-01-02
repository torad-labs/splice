// NEW: gateway Responses. A client that speaks OpenAI Responses (Codex, the ChatGPT app) sends the gateway a request
// in the shape a Responses provider's upstream already takes. Such a request is not rebuilt from an Anthropic turn:
// it goes on as it came, and the answer comes back as the upstream wrote it. What differs per provider is small and
// is the provider's to say: the id its upstream runs the model as, the conversation a request belongs to, which of
// the client's headers its upstream takes, which of the upstream's reply headers the client is given, and how an
// answer (a stream's last event, or the one JSON body of a request that asked for no stream) says how the response
// ended and what it cost.
package splice.upstream

import kotlinx.serialization.json.JsonObject
import splice.core.turn.Usage

/** How a relayed response's stream said it ended: what the whole response cost, and whether its own last event says
 *  the response [failed]. */
public data class RelayedEnd(val usage: Usage, val failed: Boolean)

/** What a provider whose upstream speaks OpenAI Responses says of a Responses request a client sent. */
public interface ResponsesRelay {
    /** [request] as the upstream takes it: every field the client's own, and `model` the id this provider's upstream
     *  runs it as, which a selector, a readable name or a window hint in the request all come down to. */
    public fun body(request: JsonObject): RoundBody

    /** The conversation [request] belongs to, where it says: what keeps a conversation on one login and names it
     *  on its Requests rows. */
    public fun session(request: JsonObject): String? = null

    /** Whether the upstream is sent the client's request header [name]. None by default: a header is the client's
     *  word to its own vendor, and only a provider that is that vendor knows which of them its upstream reads. */
    public fun carries(name: String): Boolean = false

    /** Whether the client is given the upstream's reply header [name]. None by default, for the same reason. */
    public fun returns(name: String): Boolean = false

    /** How stream event [event] says the whole response ended, or null for an event that is not its last. */
    public fun ended(event: JsonObject): RelayedEnd?

    /** How [response] ended when the upstream answered with the whole response as one JSON body, which it does for a
     *  request that did not ask for a stream; null for a body that is not a response. */
    public fun answered(response: JsonObject): RelayedEnd? = null
}
