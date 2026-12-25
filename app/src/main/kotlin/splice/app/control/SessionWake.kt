package splice.app.control

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splice.app.control.mount.BoundResource
import splice.app.control.wake.Seat
import splice.app.control.wake.SessionResetWake
import splice.app.control.wake.SessionWakePolicy
import splice.app.control.wake.SessionWakeTimers
import splice.app.control.wake.StoppedSession
import splice.app.control.wake.StoppedSessions
import splice.app.control.wake.WakeAction
import splice.app.control.wake.WakeAsk
import splice.app.control.wake.WakeLedger
import splice.app.control.wake.WakeLine
import splice.app.control.wake.WakeNow
import splice.app.control.wake.WakeQueue
import splice.app.control.wake.WakeSender
import splice.core.config.KnobWords
import splice.core.failure.HeadVoice
import splice.core.failure.SessionNote
import splice.core.util.Cancellables
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.sessions.http.SessionEnding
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

/** The app joins a head's ending stream with its head name without making sessions depend on turns. */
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
internal data class SessionWakeOut(val sender: WakeSender, val ledger: WakeLedger, val setting: SessionWakeSetting)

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
    private val acted = ConcurrentHashMap<String, Long>()
    private var subscriptions: List<AutoCloseable> = emptyList()

    override fun start() {
        subscriptions = observers.observe(SessionWakeEvent(timers::record))
        work.launch {
            while (isActive) {
                Cancellables.runCatchingCancellable { look() }.onFailure { failed("the look at stopped sessions", it) }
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
        work.launch {
            queue.offer(stopped.all().filter { it.ending.head == head }.map { ask(it, SessionNote.NEW_LOGIN) })
        }
    }

    /** Arms the reset of every stop, those no request row announced among them, and offers the ones whose limit is
     *  over: a head that serves again, or a reset that passed while seatd did not answer. */
    private fun look() {
        if (out.setting.word() == KnobWords.WAKE_OFF) return
        val now = stopped.look()
        now.all.forEach { timers.record(it.record.sessionId.orEmpty(), it.ending) }
        val over = now.all.map { it to if (it in now.freed) SessionNote.FREED else passed(it.ending) }
        queue.offer(over.filter { (session, note) -> due(session, note) }.map { (session, note) -> ask(session, note) })
    }

    private fun passed(ending: SessionEnding): SessionNote =
        if (ending.resetMs == null) SessionNote.RETRY else SessionNote.RESET

    /** The timer's deadline came; the queue reads the newest ending and the live registry again before it acts. */
    private suspend fun reset(session: String, expected: SessionEnding) {
        val now = stopped.of(session) ?: return
        if (now.ending.atMs != expected.atMs || now.ending.head != expected.head) return
        queue.offer(listOf(ask(now, passed(now.ending))))
    }

    private fun ask(session: StoppedSession, note: SessionNote) = WakeAsk(
        session = session.record.sessionId.orEmpty(),
        head = session.ending.head.orEmpty(),
        note = note,
        stoppedAtMs = session.ending.atMs,
        midWork = session.stop?.midWork == true,
    )

    private fun due(session: StoppedSession, note: SessionNote): Boolean {
        val id = session.record.sessionId.orEmpty()
        val head = session.ending.head.orEmpty()
        return policy.ready(head, session.record, session.ending, note, acted[id] ?: 0L) &&
            policy.unhandled(session, note, out.ledger.last(id)) && policy.held(session, note, head) == null
    }

    private suspend fun wake(ask: WakeAsk): Boolean =
        Cancellables.runCatchingCancellable { release(ask) }.getOrElse {
            failed("${ask.session} on ${ask.head}", it)
            false
        }

    /** Asking seatd takes time, so the session is checked before it and once more right before the send. */
    private suspend fun release(ask: WakeAsk): Boolean {
        val asked = stillDue(ask) ?: return false
        return when (val seat = out.sender.seat(ask.session)) {
            is Seat.Found -> stillDue(ask)?.let { deliver(it, seat.name) } ?: false
            is Seat.None -> unreached(asked, seat.reason)
            is Seat.Unknown -> {
                // seatd did not answer: the stop stays open and the next look tries again
                log("[session-wake] ${LogSafe.str(ask.session)} waits for seatd: ${LogSafe.str(seat.reason)}")
                false
            }
        }
    }

    /** Everything is read again here: the setting, the registration, the ending and the conversation. */
    private fun stillDue(ask: WakeAsk): WakeAsk? {
        val now = stopped.of(ask.session)?.takeIf { out.setting.word() != KnobWords.WAKE_OFF } ?: return null
        val ready = policy.ready(ask.head, now.record, now.ending, ask.note, acted[ask.session] ?: 0L)
        if (!ready || !policy.unhandled(now, ask.note, out.ledger.last(ask.session))) return null
        val holder = policy.held(now, ask.note, ask.head) ?: return ask(now, ask.note)
        log("[session-wake] left ${LogSafe.str(ask.session)} to ${LogSafe.str(holder)} on ${LogSafe.str(ask.head)}")
        return null
    }

    private suspend fun deliver(ask: WakeAsk, seat: String): Boolean {
        val text = HeadVoice(ask.head, loginCommand = null).anyTurn.note(ask.note).text
        if (out.setting.word() != KnobWords.WAKE_ON) {
            write(ask, WakeAction.WOULD_WAKE, text)
            log("[session-wake] would wake ${LogSafe.str(ask.session)} on ${LogSafe.str(ask.head)}")
            return true
        }
        // written before it is sent: a daemon that dies in between leaves the session stopped, never woken twice
        write(ask, WakeAction.SENDING, text)
        val failure = out.sender.send(seat, "splice-wake-${ask.session}-${ask.stoppedAtMs}", text)
        if (failure != null) return unreached(ask, failure)
        write(ask, WakeAction.WOKEN, text)
        log("[session-wake] released ${LogSafe.str(ask.session)} on ${LogSafe.str(ask.head)}")
        return true
    }

    /** Listed, and never tried again for this stop. Nothing was started, so the next session need not wait. */
    private fun unreached(ask: WakeAsk, reason: String): Boolean {
        write(ask, WakeAction.UNREACHABLE, reason)
        log("[session-wake] could not wake ${LogSafe.str(ask.session)}: ${LogSafe.str(reason)}")
        return false
    }

    private fun write(ask: WakeAsk, action: WakeAction, note: String) {
        out.ledger.add(
            WakeLine(ask.session, ask.head, ask.stoppedAtMs, ask.midWork, policy.clock(), action, note),
        )
    }

    private fun failed(what: String, failure: Throwable) {
        log("[session-wake] ${LogSafe.str(what)} failed: ${LogSafe.str(SafeFailureText.render(failure))}")
    }
}
