package splice.app.control.wake

import splice.app.control.SessionWakeOut
import splice.core.config.KnobWords
import splice.core.failure.HeadVoice
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.sessions.note.NoteOutcome

/** Reads the session again and returns its wake as it stands now, or null when it no longer needs one. */
internal fun interface StillDue {
    fun check(ask: WakeAsk): WakeAsk?
}

/** Takes one due wake to its session's seat and writes down what became of it. One that did not get through stays
 *  open for the next look: seatd types a message once however often it is sent under one key. */
internal class WakeDelivery(
    private val out: SessionWakeOut,
    private val clock: WallClock,
    private val log: LogSink,
) {
    private val open = OpenWakes(clock)

    /** The wakes that did not get through yet. */
    fun unfinished(): List<WakeAsk> = open.asks()

    fun drop(session: String) = open.close(session)

    /** True when the session was started, or may have been, and the next one waits its turn. */
    suspend fun take(ask: WakeAsk, due: StillDue): Boolean {
        val tooOld = ask.tooOld
        return when {
            tooOld != null -> leave(ask, tooOld)
            sends(ask) -> wake(ask, due)
            else -> list(ask)
        }
    }

    private fun sends(ask: WakeAsk): Boolean = ask.standing || out.setting.word() == KnobWords.WAKE_ON

    /** Asking seatd takes time, so [due] is asked once more right before the send. */
    private suspend fun wake(ask: WakeAsk, due: StillDue): Boolean {
        val seat = out.sender.seat(ask.session)
        val now = due.check(ask)
        return when {
            now == null -> false
            !sends(now) -> list(now)
            seat is Seat.Found -> deliver(now, seat.name)
            else -> outside(now, seat)
        }
    }

    /** Nothing is started, so the next session need not wait. */
    private fun list(ask: WakeAsk): Boolean {
        done(ask, WakeAction.WOULD_WAKE, "would wake", words(ask))
        return false
    }

    /** A session in a terminal of its own takes the note on its own inbox. One whose send through seatd got no clear
     *  answer waits for seatd, which alone knows that a second send is the same message. */
    private suspend fun outside(ask: WakeAsk, seat: Seat): Boolean {
        val reason = (seat as? Seat.None)?.reason ?: (seat as? Seat.Unknown)?.reason.orEmpty()
        val unanswered = out.ledger.last(ask.session)?.unanswered(ask.stoppedAtMs) == true
        val noWayIn = seat is Seat.None
        val mayHaveArrived = unanswered && !open.nothingSent(ask)
        return if (mayHaveArrived) unreached(ask, reason, noWayIn) else ownInbox(ask, reason, noWayIn)
    }

    private suspend fun ownInbox(ask: WakeAsk, reason: String, noWayIn: Boolean): Boolean {
        val text = words(ask)
        return when (val sent = out.notes.send(ask.stopped.record, text)) {
            NoteOutcome.Submitted -> done(ask, WakeAction.WOKEN, "released", text)
            is NoteOutcome.Refused -> unreached(ask, reason, noWayIn, nothingSent = true)
            // it may have arrived, so it is not sent again
            is NoteOutcome.Failed -> done(ask, WakeAction.UNREACHABLE, "could not reach", sent.reason)
        }
    }

    private fun words(ask: WakeAsk): String =
        HeadVoice(ask.head, loginCommand = null).anyTurn.note(ask.note).text

    private fun leave(ask: WakeAsk, reason: String): Boolean {
        write(ask, WakeAction.LEFT_ALONE, reason)
        open.close(ask.session)
        log("[session-wake] left ${LogSafe.str(ask.session)} alone: ${LogSafe.str(reason)}")
        return false
    }

    private suspend fun deliver(ask: WakeAsk, seat: String): Boolean {
        // a send that got no clear answer is repeated in its own words: seatd refuses other words under the same key
        val begun = out.ledger.last(ask.session)?.takeIf { it.unanswered(ask.stoppedAtMs) }
        val text = begun?.note ?: words(ask)
        // written before it is sent, so a daemon that dies in between repeats this send and never makes a second one
        if (begun == null) write(ask, WakeAction.SENDING, text)
        return when (val sent = out.sender.send(seat, "splice-wake-${ask.session}-${ask.stoppedAtMs}", text)) {
            WakeAnswer.Taken -> done(ask, WakeAction.WOKEN, "released", text)
            // nothing was typed now; an earlier try that got no clear answer may have been
            is WakeAnswer.Refused ->
                if (begun == null || open.nothingSent(ask)) {
                    ownInbox(ask, sent.reason, noWayIn = false)
                } else {
                    unreached(ask, sent.reason, noWayIn = false)
                }
            is WakeAnswer.Unsure -> {
                unreached(ask, sent.reason, noWayIn = false)
                true
            }
        }
    }

    private fun done(ask: WakeAsk, action: WakeAction, word: String, text: String): Boolean {
        write(ask, action, text)
        open.close(ask.session)
        log("[session-wake] ${LogSafe.str(word)} ${LogSafe.str(ask.session)} on ${LogSafe.str(ask.head)}")
        return true
    }

    /** Nothing was started, so the next session need not wait. */
    private fun unreached(ask: WakeAsk, reason: String, noWayIn: Boolean, nothingSent: Boolean = false): Boolean {
        when (open.keep(ask, reason, noWayIn, nothingSent)) {
            OpenWakes.Kept.GIVEN_UP -> {
                write(ask, WakeAction.UNREACHABLE, reason)
                open.close(ask.session)
                log("[session-wake] could not wake ${LogSafe.str(ask.session)}: ${LogSafe.str(reason)}")
            }
            OpenWakes.Kept.NEW ->
                log("[session-wake] ${LogSafe.str(ask.session)} waits for seatd: ${LogSafe.str(reason)}")
            OpenWakes.Kept.AGAIN -> Unit
        }
        return false
    }

    private fun write(ask: WakeAsk, action: WakeAction, note: String) {
        out.ledger.add(WakeLine(ask.session, ask.head, ask.stoppedAtMs, ask.midWork, clock(), action, note))
    }
}
