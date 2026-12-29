// PORT-OF: ChatStreamTranslator.kt @ e2e0d0f — invariants unchanged: CX-18's usage alias reads,
// on their own type with the three buckets they fill, moved verbatim.
package splice.dialect.chat

import kotlinx.serialization.json.JsonObject
import splice.core.server.TurnSpeed
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.core.turn.UsageMeasure
import splice.core.turn.UsageOrigin
import splice.core.turn.UsageServing
import splice.core.util.JsonScalars

/** The chat dialect's usage accounting: the three token buckets and the CX-18 alias chain that
 *  fills them from a real-world backend's usage object. */
internal class ChatUsage {

    internal var inputTokens = 0L
    internal var outputTokens = 0L
    internal var cachedTokens = 0L

    /** How fast a llama-server read and wrote this round, from its `timings`; null from any other server. */
    internal var speed: TurnSpeed? = null

    private val reported = mutableSetOf<UsageField>()
    private val measured = mutableSetOf<UsageMeasure>()

    internal fun toUsage(): Usage = Usage(
        inputTokens,
        outputTokens,
        cachedTokens,
        reported = reported.toSet(),
        origin = UsageOrigin(measured = measured.toSet(), serving = UsageServing(speed = speed)),
    )

    /** The backend has reported the round's output tokens: the bill a finished stream sends last. */
    internal val billed: Boolean get() = UsageField.OUTPUT in reported

    internal fun usage(evt: JsonObject) {
        ChatTimings.of(evt)?.let { speed = it }
        val u = evt["usage"] as? JsonObject ?: return
        // CX-18: OpenRouter's Responses-shaped routes and several OpenAI-compatible servers report
        // the two main buckets under the input_/output_ spelling; reading only prompt_/completion_
        // landed those turns at zero usage. Canonical spelling first — a backend emitting both is
        // read by the standard field.
        JsonScalars.firstLong(u, "prompt_tokens", "input_tokens")?.let {
            inputTokens = it
            reported += setOf(UsageField.INPUT, UsageField.CACHED, UsageField.CACHE_WRITE)
            measured += UsageMeasure.INPUT
        }
        JsonScalars.firstLong(u, "completion_tokens", "output_tokens")?.let {
            outputTokens = it
            reported += UsageField.OUTPUT
            measured += UsageMeasure.OUTPUT
        }
        cached(u)
    }

    private fun cached(u: JsonObject) {
        // Prompt-cache read tokens — surfaced so the HUD/cache-log see a real hit rate. Details
        // field first (OpenAI standard: prompt_tokens_details.cached_tokens), then flat `cached_tokens`,
        // then DeepSeek's `prompt_cache_hit_tokens`. RAW here: prompt_tokens already INCLUDES this
        // cached portion and HeadServer disjoints them, so subtracting here would double-subtract.
        // The Responses spelling carries the same nested object under input_tokens_details; a backend that
        // reports the input_/output_ buckets reports its cache there, so it is read the same way.
        val nestedCached = listOf("prompt_tokens_details", "input_tokens_details")
            .firstNotNullOfOrNull { JsonScalars.firstLong(u[it] as? JsonObject, "cached_tokens") }
        val flatCached = JsonScalars.firstLong(u, "cached_tokens", "prompt_cache_hit_tokens")
        val cached = nestedCached?.takeIf { it > 0 } ?: flatCached ?: nestedCached ?: return
        reported += UsageField.CACHED
        // Billing keeps the last count it could read: a negative one is not evidence of a zero cache read.
        if (cached >= 0) {
            cachedTokens = cached
            measured += UsageMeasure.CACHE_READ
        } else {
            measured -= UsageMeasure.CACHE_READ
        }
    }
}
