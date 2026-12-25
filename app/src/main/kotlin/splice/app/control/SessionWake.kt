package splice.app.control

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splice.app.control.mount.BoundResource
import splice.app.control.wake.HeadStanding
import splice.app.control.wake.RESET_MARGIN_MS
import splice.app.control.wake.SessionResetWake
import splice.app.control.wake.SessionWakePolicy
import splice.app.control.wake.SessionWakeTimers
import splice.app.control.wake.StillDue
import splice.app.control.wake.StoppedNow
import splice.app.control.wake.StoppedSession
import splice.app.control.wake.StoppedSessions
import splice.app.control.wake.WakeAsk
import splice.app.control.wake.WakeDelivery
import splice.app.control.wake.WakeLedger
import splice.app.control.wake.WakeNow
import splice.app.control.wake.WakeQueue
import splice.app.control.wake.WakeSender
import splice.core.config.KnobWords
import splice.core.failure.SessionNote
import splice.core.util.Cancellables
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.sessions.http.SessionEnding
import splice.sessions.note.SessionNoteSender
import splice.sessions.registry.SessionRecord
import splice.upstream.LifecycleScope
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessWaiter
import java.util.concurrent.ConcurrentHashMap

// why: a login the person switches to is noticed within a minute, and each look reads only the live sessions' ends.
private const val LOOK_EVERY_MS = 60_000L

/** Whether a person or the model took this conversation up after the recorded ending. */
internal fun interface SessionTurnEnded {
    fun untouched(record: SessionRecord, endedAtMs: Long): Boolean
}

/** A pooled client's short retry already notices a newly joined login. */
internal fun interface SessionHeadPooled {
    fun pooled(head: String): Boolean
}

/** The app joins an ending stream with the key its turns are booked under without making sessions depend on turns. */
internal fun interface SessionWakeEvent {
    fun ended(session: String, ending: SessionEnding)
}

internal fun interface SessionWakeObservers {
    fun observe(listener: SessionWakeEvent): List<AutoCloseable>
}

/** The live `sessionWake` setting: one of [KnobWords.SESSION_WAKE]. */
internal fun interface SessionWakeSetting {
    fun word(): String
}

/** The way out of [SessionWake]: how a wake reaches a session, where it is written down, and whether it may be sent. */
internal data class SessionWakeOut(
    val sender: WakeSender,
    /** The session's own inbox, for one that no seat holds. */
    val notes: SessionNoteSender,
    val ledger: WakeLedger,
    val setting: SessionWakeSetting,
)

/** Wakes a live, untouched session once its recorded reset passes, a usable login joins, or its head serves again:
 *  one session at a time (WakeQueue), once per stop (WakeLedger), and checked again right before sending. */
internal class SessionWake(
    private val stopped: StoppedSessions,
    private val out: SessionWakeOut,
    scope: CoroutineScope,
    private val log: LogSink,
    private val policy: SessionWakePolicy,
    private val observers: SessionWakeObservers = SessionWakeObservers { emptyList() },
    private val waiter: Waiter = ProcessWaiter(),
) : BoundResource {
    private val work = LifecycleScope(scope.coroutineContext)
    private val timers = SessionWakeTimers(work, policy.clock, SessionResetWake(::reset))
    private val queue = WakeQueue(work, waiter, WakeNow(::wake))
    private val delivery = WakeDelivery(out, policy.clock, log)
    private val acted = ConcurrentHashMap<String, Long>()

    /** When a login last joined, by head: a session whose turn did not come yet is offered again for it. */
    private val joinedAt = ConcurrentHashMap<String, Long>()

    /** When a look last found that the plan would refuse the session again, by session. */
    private val heldAt = ConcurrentHashMap<String, Long>()

    /** What was last logged about a session or a step, so a lasting fault is one line and not one a minute. */
    private val said = ConcurrentHashMap<String, String>()
    private var subscriptions: List<AutoCloseable> = emptyList()

    override fun start() {
        subscriptions = observers.observe(SessionWakeEvent(timers::record))
        work.launch {
            while (isActive) {
                guarded("the look at stopped sessions") { look() }
                waiter.wait(LOOK_EVERY_MS)
            }
        }
    }

    override fun stop() {
        subscriptions.forEach(AutoCloseable::close)
        subscriptions = emptyList()
        work.cancel()
    }

    /** Console actions revoke an old wake even when transcript reading is disabled. */
    fun acted(session: String) {
        acted[session] = policy.clock()
    }

    /** A single-login client's long sleep cannot notice a login until this note wakes it. */
    fun joined(head: String) {
        joinedAt[head] = policy.clock()
        work.launch {
            guarded("the new login on $head") {
                queue.offer(stopped.all().filter { it.ending.head == head }.map { ask(it, SessionNote.NEW_LOGIN) })
            }
        }
    }

    /** Arms the reset of every stop, those no request row announced among them, and offers the ones whose limit is
     *  over: a head that serves again, a reset that passed, or a wake that did not get through before. */
    private fun look() {
        if (out.setting.word() == KnobWords.WAKE_OFF) return
        val now = stopped.look()
        now.forEach { (session, standing) ->
            timers.record(session.id, session.ending)
            if (standing == HeadStanding.HELD) heldAt[session.id] = policy.clock()
            session.stop?.unknown?.takeIf { session.limited }
                ?.let { words -> once("the words ${session.id} stopped with", words) }
        }
        heldAt.keys.retainAll(now.mapTo(HashSet()) { it.session.id })
        val due = now.mapNotNull { stop -> guarded("the look at ${stop.session.id}") { due(stop) } }
        // one that did not get through stands last in the queue, so it replaces the same session's fresh ask
        queue.offer(due + delivery.unfinished())
    }

    private fun due(stop: StoppedNow): WakeAsk? {
        val (session, standing) = stop
        val passed = passed(session.ending)
        val freed = session.limited && standing == HeadStanding.SERVES && !policy.over(session, passed)
        val note = when {
            (joinedAt[session.ending.head.orEmpty()] ?: 0L) > session.ending.atMs -> SessionNote.NEW_LOGIN
            freed -> SessionNote.FREED
            else -> passed
        }
        val ask = ask(session, note)
        return ask.takeIf { over(it, session, standing) && policy.held(session, it.note, it.head) == null }
    }

    private fun passed(ending: SessionEnding): SessionNote =
        if (ending.resetMs == null) SessionNote.RETRY else SessionNote.RESET

    /** The timer's deadline came; the queue reads the newest ending and the live registry again before it acts. */
    private suspend fun reset(session: String, expected: SessionEnding) {
        guarded("the reset of $session") {
            val now = stopped.of(session)?.takeIf {
                it.ending.atMs == expected.atMs && it.ending.head == expected.head
            }
            if (now != null) queue.offer(listOf(ask(now, passed(now.ending))))
        }
    }

    private fun ask(session: StoppedSession, note: SessionNote) = WakeAsk(
        session,
        note,
        tooOld = policy.tooOld(session, note, heldAt[session.id]),
        dueAtMs = when (note) {
            SessionNote.NEW_LOGIN -> joinedAt[session.ending.head.orEmpty()]
            SessionNote.RESET, SessionNote.RETRY -> session.ending.wakeAtMs(RESET_MARGIN_MS)
            SessionNote.FREED -> null
        },
    )

    /** Whether the limit [ask] is about is over for [session], and this stop has not been acted on yet. */
    private fun over(ask: WakeAsk, session: StoppedSession, standing: HeadStanding): Boolean =
        policy.ready(ask.head, session, ask.note, acted[ask.session] ?: 0L) &&
            policy.serves(ask.note, standing) &&
            (ask.note == SessionNote.NEW_LOGIN || !justHeld(ask.session)) &&
            policy.unhandled(ask, session, out.ledger.last(ask.session)?.takeUnless(ask::unspentBy))

    /** Whether the plan may have begun to serve [session] less than [RESET_MARGIN_MS] ago: a pool reads its login as
     *  free in the moment its window resets, and that can be right before the look that first sees it. */
    private fun justHeld(session: String): Boolean =
        heldAt[session]?.let { policy.clock() - it in 0 until LOOK_EVERY_MS + RESET_MARGIN_MS } == true

    private suspend fun wake(ask: WakeAsk): Boolean = guarded(ask.session) {
        val due = stillDue(ask)
        if (due == null) delivery.drop(ask.session)
        due != null && delivery.take(due, StillDue(::stillDue))
    } ?: false

    /** Everything is read again here: the setting, the registration, the ending, the conversation, and whether the head
     *  still serves, because the sessions woken before this one may have spent what it had. One that no longer does is
     *  left without a line in the ledger, and a later look offers the session again. */
    private fun stillDue(ask: WakeAsk): WakeAsk? {
        val now = stopped.of(ask.session)?.takeIf { out.setting.word() != KnobWords.WAKE_OFF } ?: return null
        if (!over(ask, now, stopped.standing(now))) return null
        val holder = policy.held(now, ask.note, ask.head) ?: return ask(now, ask.note)
        log("[session-wake] left ${LogSafe.str(ask.session)} to ${LogSafe.str(holder)} on ${LogSafe.str(ask.head)}")
        return null
    }

    /** One session's fault, whatever it is, never ends the look or the queue for the others. */
    private inline fun <R> guarded(what: String, step: () -> R): R? =
        Cancellables.runCatchingBestEffort(step)
            .onSuccess { said.remove(what) }
            .getOrElse { failure ->
                once(what, "failed: ${SafeFailureText.render(failure)}")
                null
            }

    private fun once(what: String, words: String) {
        if (said.put(what, words) != words) log("[session-wake] ${LogSafe.str(what)}: ${LogSafe.str(words)}")
    }
}
