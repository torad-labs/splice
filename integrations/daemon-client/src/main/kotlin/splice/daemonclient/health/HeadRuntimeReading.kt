// NEW: one head's or gateway provider's error counters, which /api/heads and /api/gateway write under the same names.
package splice.daemonclient.health

import kotlinx.serialization.json.JsonObject
import splice.core.head.RateLimitHealth
import splice.core.util.JsonScalars
import splice.daemonclient.HeadRuntime

internal object HeadRuntimeReading {
    fun read(key: String, health: JsonObject): HeadRuntime {
        val providerTurns = JsonScalars.long(health, "provider_rate_limit_turns")?.takeIf { it >= 0 }
        val heldTurns = JsonScalars.long(health, "cooldown_held_turns")?.takeIf { it >= 0 }
        val rates = if (providerTurns == null || heldTurns == null) null else RateLimitHealth(providerTurns, heldTurns)
        return HeadRuntime(
            key = key,
            localOriginErrors = JsonScalars.long(health, "localOriginErrors") ?: 0L,
            providerErrors = JsonScalars.long(health, "providerErrors") ?: 0L,
            rateLimit = rates,
        )
    }
}
