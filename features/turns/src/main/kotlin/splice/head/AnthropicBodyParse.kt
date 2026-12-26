// NEW: the one body-parse expression both request handlers share (HD-24). prepareTurn and
// handleCountTokens each spelled out
// `Cancellables.runCatchingCancellable { AnthropicParse.parseAnthropicBody(text) }.getOrNull()`
// and turned the null into a client 400 — the same call, the same null-on-failure contract, in the
// only two places a raw body becomes a typed turn. Naming it also keeps splice.core.parse and
// splice.core.util out of both handlers.
package splice.head

import kotlinx.serialization.json.JsonObject
import splice.core.parse.AnthropicParse
import splice.core.parse.AnthropicTurnBody
import splice.core.util.Cancellables
import splice.core.util.JsonWire

internal class AnthropicBodyParse {
    /** The failure travels with the rejection, so a client 400 is never silent in the daemon log
     *  (2026-09-05: a byte-identical retry was 400'd with no line saying why). */
    fun parse(text: String, parsed: JsonObject? = null): Result<AnthropicTurnBody> =
        Cancellables.runCatchingCancellable {
            JsonWire.requireRequestNesting(text)
            // [parsed] is [text] already read by the gateway (GatewayTurn.request): the same object, decoded once.
            parsed?.let(AnthropicParse::fromRaw) ?: AnthropicParse.parseAnthropicBody(text)
        }
}
