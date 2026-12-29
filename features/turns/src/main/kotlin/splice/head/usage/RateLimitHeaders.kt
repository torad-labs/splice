// PORT-OF: UsageHud.kt (UsageStore) @ d8653a0 — invariants unchanged: the ratelimit header codec
// (parse/format only, no lock, no file), moved verbatim onto its own collaborator (HD-24,
// 2026-08-17).
package splice.head.usage

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.usage.QuotaHeaderRead
import splice.core.usage.RateLimitState
import splice.core.util.JsonWire
import splice.core.util.WallClock

/** Ratelimit header codec: [QuotaHeaderRead] in, [PendingRateLimit] or a parsed [RateLimitState] out. */
internal class RateLimitHeaders(private val clock: WallClock) {
    private val usageJson = UsageJson()

    /** Parses x-ratelimit-limit-tokens / -remaining-tokens / -reset-tokens into a pending payload
     *  paired with its already-parsed state (see [PendingRateLimit]); null without a limit.
     *  `internal`, not `public`: it returns the internal [PendingRateLimit]. */
    internal fun pendingFrom(header: QuotaHeaderRead): PendingRateLimit? {
        val limit = header("x-ratelimit-limit-tokens")?.toLongOrNull() ?: return null
        val remaining = header("x-ratelimit-remaining-tokens")?.toLongOrNull()
        val reset = header("x-ratelimit-reset-tokens")?.takeIf { it.isNotEmpty() }
        val payload = buildJsonObject {
            put("limit_tokens", limit)
            put("remaining_tokens", remaining)
            put("reset_tokens", reset)
            put("updated_at", clock())
        }
        return PendingRateLimit(JsonWire.string(payload) + "\n", rateLimitStateFrom(payload))
    }

    /** RateLimitState field mapping, single-sourced so the pending-payload and on-disk paths
     *  cannot drift (review 2026-07-22 round 3). Widened from private to internal (HD-24):
     *  RateLimitStore's on-disk read path calls it from a different file, and internal is already
     *  module-wide — `public` grew :daemon-head's API for a function nothing outside it reads (review
     *  2026-08-28, PR 99). */
    internal fun rateLimitStateFrom(obj: JsonObject): RateLimitState = RateLimitState(
        limitTokens = usageJson.num(obj["limit_tokens"]),
        remainingTokens = usageJson.num(obj["remaining_tokens"]),
        resetTokens = (obj["reset_tokens"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
        updatedAt = usageJson.num(obj["updated_at"]),
    )
}
