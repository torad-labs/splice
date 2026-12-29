// Split out of SessionContinue.kt (Wave 6): where a move's resume lands — the pane it ran in, the
// person's own shell, or a new terminal — and the refusals that hold a terminal back.
package splice.sessions.http.moves

import io.ktor.http.HttpStatusCode
import splice.core.session.SessionPane
import splice.core.util.Cancellables
import splice.http.JsonReply
import splice.sessions.http.NO_TERMINAL_TO_DRIVE
import splice.sessions.http.Refusal
import splice.sessions.http.Refusals
import splice.sessions.http.SessionDrive
import splice.sessions.http.teams.SessionDriver

/** Keeps a relaunch in the session's existing pane while its client is replaced, and resumes a
 *  move where the person is. */
internal class ResumeLauncher(
    private val drive: SessionDrive,
    private val arrival: MoveArrival,
) {
    /** Where a relaunch happens: in the pane the session already runs in. */
    val inPlace = SessionInPlaceRelaunch(
        arrival,
        SessionInPlaceRelaunch.TerminalRefusal { refusedByTerminal(it) },
        SessionInPlaceRelaunch.OpenFallback { move, beside -> openNew(move, beside) },
    )

    /** The resume where the person is: the pane the session ran in for a relaunch, his own shell when one is left in
     *  front, else a new terminal. */
    suspend fun resume(driving: SessionDriver, pane: SessionPane, move: Move): JsonReply {
        driving.panes.forget(move.session)
        if (move.relaunch) inPlace.restartIn(driving, pane, move)?.let { return it }
        if (!driving.terminal.isOpen(pane)) return openNew(move, beside = pane)
        // his own shell is in front again: the resume is typed there, the way he would type it
        val line = arrival.line(move.argv)
        val failure = Cancellables.runCatchingCleanup { driving.terminal.send(pane, line) }.exceptionOrNull()
        // a send that failed may still have started it, so it is waited for before the session is given back
        return arrival.await(driving, Attempt(pane, Ran.TYPED, failure), move)
    }

    suspend fun openNew(move: Move, beside: SessionPane? = null): JsonReply {
        val driving = drive.driver() ?: return unwired()
        val pane = Cancellables.runCatchingCleanup {
            driving.terminal.open(move.session, move.argv, move.folder, beside)
        }.getOrElse { failure ->
            // a session that had already ended is where it was
            if (move.pid == null) return refusedByTerminal(failure)
            return arrival.unopened(driving, move, beside, failure)
        }
        driving.panes.remember(move.session, pane)
        return arrival.await(driving, Attempt(pane, Ran.OPENED), move)
    }

    fun unwired(): JsonReply =
        Refusals.reply(HttpStatusCode.ServiceUnavailable, NO_TERMINAL_TO_DRIVE, Refusal.NO_TERMINAL)

    fun refusedByTerminal(failure: Throwable): JsonReply = Refusals.reply(
        HttpStatusCode.BadGateway,
        arrival.refusal(failure),
        Refusal.REFUSED,
    )
}
