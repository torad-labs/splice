package splice.usage.observability

import java.util.concurrent.TimeUnit

// why: slow storage cannot hold any one step of a stop longer than this.
private const val STEP_SETTLE_MS = 5_000L

/** How long a closing recorder may still wait for the writes it has queued: [withinMs] over all its steps together, and
 *  in one step never more than that step allows. A write that is not awaited still runs, and the record says it was
 *  not seen to land. */
internal class PerfSettle(withinMs: Long) {
    private val began = System.nanoTime()
    private val withinNanos = TimeUnit.MILLISECONDS.toNanos(withinMs)

    fun leftMs(stepMs: Long = STEP_SETTLE_MS): Long {
        val left = TimeUnit.NANOSECONDS.toMillis(withinNanos - (System.nanoTime() - began))
        return left.coerceIn(0L, stepMs)
    }
}
