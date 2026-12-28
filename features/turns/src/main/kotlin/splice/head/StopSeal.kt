// The last wait of a head's drain: both the turn and the write of its reply must end.
package splice.head

import splice.upstream.Waiter
import splice.upstream.retry.InflightGate
import java.util.concurrent.TimeUnit

/** How often the wait looks again. */
private const val SEAL_POLL_MS = 50L

/** Gate release and handler return can both precede the last HTTP write. Give the reply the rest of the
 *  existing seal budget, never a second deadline. */
internal class StopSeal(
    private val gate: InflightGate,
    private val calls: ActiveCalls,
    private val waiter: Waiter,
) {
    /** Waits, polling through the injected waiter, until the head is idle or [deadlineNs] (a nanoTime reading) passes. */
    suspend fun settle(deadlineNs: Long) {
        while (gate.snapshot().inflight + calls() > 0) {
            val left = deadlineNs - System.nanoTime()
            if (left <= 0) return
            waiter.wait(TimeUnit.NANOSECONDS.toMillis(left).coerceIn(1L, SEAL_POLL_MS))
        }
    }
}

/** Calls whose handler or response is still in flight for this head or gateway provider. */
internal fun interface ActiveCalls {
    operator fun invoke(): Int
}
