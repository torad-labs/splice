// NEW: split from UpstreamTransport — the generic retry backoff curve.
package splice.upstream.transport

import splice.upstream.RetryBackoff
import splice.upstream.Waiter
import kotlin.random.Random

/** Exponential backoff, jittered by [jitterPct], capped at [capMs]; a server Retry-After rides as a floor. */
internal class UpstreamBackoff(
    private val waiter: Waiter,
    private val baseMs: Long,
    private val capMs: Long,
    private val jitterPct: Int,
) {
    public fun backoff(): RetryBackoff = RetryBackoff { attempt, minDelayMs ->
        val base = cappedExponentialBase(baseMs, capMs, attempt)
        val jittered = (base * jitterMultiplier(jitterPct)).toLong()
        waiter.wait(maxOf(jittered, minDelayMs))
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

/** [UpstreamBackoff] over a curve read at every sleep, so a widened cap or base governs the next attempt. */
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
