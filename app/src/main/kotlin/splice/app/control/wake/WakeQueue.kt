package splice.app.control.wake

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import splice.core.failure.SessionNote
import splice.upstream.Waiter

// why: two sessions a minute. Every session at once would spend the window that just opened.
internal const val WAKE_GAP_MS = 30_000L

/** A session whose limit is over, waiting for its turn to be woken. */
internal data class WakeAsk(
    val session: String,
    val head: String,
    val note: SessionNote,
    val stoppedAtMs: Long,
    val midWork: Boolean,
)

/** Checks the session again and acts on it; false when it no longer needs a wake, which costs no slot. */
internal fun interface WakeNow {
    suspend fun wake(ask: WakeAsk): Boolean
}

/** Wakes one session per [WAKE_GAP_MS]: those cut in the middle of work first, then those stopped longest. */
internal class WakeQueue(
    private val scope: CoroutineScope,
    private val waiter: Waiter,
    private val now: WakeNow,
) {
    private val order = compareByDescending(WakeAsk::midWork).thenBy(WakeAsk::stoppedAtMs)
    private val waiting = LinkedHashMap<String, WakeAsk>()
    private var draining = false

    /** Every session whose limit ended together is offered together, so the order holds among them. */
    fun offer(asks: List<WakeAsk>) {
        synchronized(waiting) {
            asks.forEach { waiting[it.session] = it }
            if (draining || waiting.isEmpty()) return
            draining = true
        }
        scope.launch { drain() }
    }

    private fun next(): WakeAsk? = synchronized(waiting) {
        val first = waiting.values.minWithOrNull(order)
        if (first == null) draining = false else waiting.remove(first.session)
        first
    }

    private suspend fun drain() {
        while (true) {
            val ask = next() ?: return
            if (now.wake(ask)) waiter.wait(WAKE_GAP_MS)
        }
    }
}
