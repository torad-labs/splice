package splice.app.control.wake

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import splice.core.failure.SessionNote
import splice.upstream.Waiter

// why: two sessions a minute. Every session at once would spend the window that just opened.
internal const val WAKE_GAP_MS = 30_000L

private val SENT_NOTHING = setOf(WakeAction.WOULD_WAKE, WakeAction.UNREACHABLE, WakeAction.LEFT_ALONE)

/** A session whose limit is over, waiting for its turn to be woken. */
internal data class WakeAsk(
    val stopped: StoppedSession,
    val note: SessionNote,
    /** Why it is written down and not woken, when its limit has been over for too long. */
    val tooOld: String? = null,
    /** When what lets the session go on came about: its reset or the login that joined. */
    val dueAtMs: Long? = null,
    /** Tried before without getting through. */
    val again: Boolean = false,
) {
    val session: String get() = stopped.id
    val head: String get() = stopped.ending.head.orEmpty()
    val stoppedAtMs: Long get() = stopped.ending.atMs
    val midWork: Boolean get() = stopped.stop?.midWork == true

    /** Whether it is sent on `sessionWake = "list"` too. */
    val standing: Boolean get() = stopped.standingWake(note)

    /** A wake that is only listed never takes the place of one for the same stop that is sent. */
    fun insteadOf(waiting: WakeAsk): WakeAsk {
        val sameStop = waiting.stoppedAtMs == stoppedAtMs
        return if (sameStop && waiting.standing) waiting.takeUnless { standing } ?: this else this
    }

    /** A line that says nothing was sent uses up only what had come about when it was written. */
    fun unspentBy(last: WakeLine): Boolean =
        standing && last.action in SENT_NOTHING && dueAtMs?.let { it > last.atMs } == true
}

/** Checks the session again and acts on it; false when it no longer needs a wake, which costs no slot. */
internal fun interface WakeNow {
    suspend fun wake(ask: WakeAsk): Boolean
}

/** Wakes one session per [WAKE_GAP_MS]: those cut in the middle of work first, then those stopped longest. One that did
 *  not get through before comes after all others, so that a few which never do cannot take every turn. */
internal class WakeQueue(
    private val scope: CoroutineScope,
    private val waiter: Waiter,
    private val now: WakeNow,
) {
    private val order = compareBy(WakeAsk::again).thenByDescending(WakeAsk::midWork).thenBy(WakeAsk::stoppedAtMs)
    private val waiting = LinkedHashMap<String, WakeAsk>()
    private var draining = false

    /** Every session whose limit ended together is offered together, so the order holds among them. */
    fun offer(asks: List<WakeAsk>) {
        synchronized(waiting) {
            asks.forEach { ask -> waiting.merge(ask.session, ask) { held, next -> next.insteadOf(held) } }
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

    /** However it ends, the next [offer] can start it again. */
    private suspend fun drain() {
        var emptied = false
        try {
            while (!emptied) {
                val ask = next()
                emptied = ask == null
                if (ask != null && now.wake(ask)) waiter.wait(WAKE_GAP_MS)
            }
        } finally {
            if (!emptied) synchronized(waiting) { draining = false }
        }
    }
}
