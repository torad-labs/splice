package splice.app.control.wake

import splice.core.util.WallClock
import java.util.concurrent.ConcurrentHashMap

// why: seatd opens its seats' inboxes only a moment after it starts, so one "no way in" may be about seatd and not
// about the session. One that has stood through several looks is the session's own.
private const val NO_WAY_IN_MS = 300_000L

/** The wakes that did not get through, each offered again at every look until it does or its session moved on. */
internal class OpenWakes(private val clock: WallClock) {
    /** What a wake that did not get through is: new, the same as at the last look, or not to be tried again. */
    enum class Kept { NEW, AGAIN, GIVEN_UP }

    private data class Open(
        val ask: WakeAsk,
        val reason: String,
        val noWayInSinceMs: Long?,
        val nothingSent: Boolean,
    )

    private val open = ConcurrentHashMap<String, Open>()

    fun asks(): List<WakeAsk> = open.values.map { it.ask.copy(again = true) }

    fun close(session: String) {
        open.remove(session)
    }

    /** Whether every way tried so far turned [ask]'s message down, so that none of it can have arrived. */
    fun nothingSent(ask: WakeAsk): Boolean = before(ask)?.nothingSent == true

    private fun before(ask: WakeAsk): Open? = open[ask.session]?.takeIf { it.ask.stoppedAtMs == ask.stoppedAtMs }

    /** [noWayIn]: seatd answered that it cannot write to this session, as opposed to not taking this message now. */
    fun keep(ask: WakeAsk, reason: String, noWayIn: Boolean, nothingSent: Boolean): Kept {
        val before = before(ask)
        val since = if (noWayIn) before?.noWayInSinceMs ?: clock() else null
        open[ask.session] = Open(ask, reason, since, nothingSent)
        return when {
            since != null && clock() - since >= NO_WAY_IN_MS -> Kept.GIVEN_UP
            before?.reason == reason -> Kept.AGAIN
            else -> Kept.NEW
        }
    }
}
