// NEW: split from UpstreamTransport — the generic retry backoff curve.
package splice.upstream.transport

import splice.upstream.RetryBackoff
import splice.upstream.Waiter
import kotlin.random.Random

/** Exponential backoff over a curve read at every sleep, jittered and capped by it, so a widened cap or base governs
 *  the next attempt; a server Retry-After rides as a floor. */
internal class LiveUpstreamBackoff(
    private val waiter: Waiter,
    private val curve: LiveRetryCurve,
) {
    public fun backoff(): RetryBackoff = RetryBackoff { attempt, minDelayMs ->
        val now = curve()
        val base = cappedExponentialBase(now.baseMs, now.capMs, attempt)
        waiter.wait(maxOf((base * jitterMultiplier(now.jitterPct)).toLong(), minDelayMs))
    }

    private fun jitterMultiplier(pct: Int): Double =
        if (pct == 0) 1.0 else Random.nextDouble((100 - pct) / 100.0, (100 + pct) / 100.0)

    private fun cappedExponentialBase(baseMs: Long, maxMs: Long, attempt: Int): Long {
        var current = baseMs
        repeat(attempt.coerceAtLeast(0)) {
            current = if (current > maxMs / 2) maxMs else current * 2
        }
        return minOf(current, maxMs)
    }
}
