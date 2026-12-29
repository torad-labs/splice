// Split out of SessionContinue.kt (Wave 6): what a planned move executes in its pane, from the
// Stop to `/exit` and the wait for the client to leave.
package splice.sessions.http.moves

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.session.SessionKey
import splice.core.session.SessionPane
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.http.JsonReply
import splice.sessions.http.PaneTurns
import splice.sessions.http.Refusal
import splice.sessions.http.Refusals
import splice.sessions.http.SessionDrive
import splice.sessions.http.teams.SessionDriver
import splice.sessions.registry.SessionSource

// why: Claude Code's /exit flushes and quits within a second or two; past this the client is holding on something
// the person has to see, and nothing is started on top of it.
private const val EXIT_SECONDS = 15L

// why: a stopped turn settles within a second; past this it is still running and nothing is typed over it.
private const val STOP_SECONDS = 10L
private const val EXIT_COMMAND = "/exit"
private const val MOVE_CLOSED = "its terminal is closed, so there is no client to move"
private const val MOVE_NOT_OURS =
    "splice did not start this session, so it cannot move it from here; exit it and resume it on the other command"

// why: Claude Code 2.1.310's word for a client idle at its prompt with background shells running, which its own session
// list counts as working. Its /exit answers "Background work is running" with "Exit and stop tasks" focused.

/** What the press asked beyond the move: whether to empty the prompt, and the session's act count as it came. */
internal data class MoveAsk(val request: MoveRequest, val seen: Long, val turn: String?) {
    fun permitsStop(): Boolean {
        if (!request.stop) return false
        return request.turn == null || request.turn == turn
    }
}

internal class HandoverExecutor(
    private val drive: SessionDrive,
    private val handover: SessionHandover,
    private val resume: ResumeLauncher,
    private val registry: SessionSource?,
) {
    private val busy = setOf("working", "busy")
    private val identity = MoveIdentity()
    private val lookup = MoveLookup(registry)

    /** A client still running is ended in its pane first; one already gone goes on in a new terminal. A relaunch holds
     *  the pane around the whole handover, so the pane outlives the client and the session comes back in it. */
    suspend fun execute(move: Move, ask: MoveAsk): JsonReply {
        val pid = move.pid ?: return resume.openNew(move)
        val driving = drive.driver() ?: return resume.unwired()
        val at = drive.locate(driving, move.session, MOVE_NOT_OURS, MOVE_CLOSED)
        val pane = at.pane
        return when {
            pane == null -> requireNotNull(at.refusal)
            move.relaunch -> resume.inPlace.held(driving, pane) { handOver(driving, pane, pid, move, ask) }
            else -> handOver(driving, pane, pid, move, ask)
        }
    }

    /** End the client in [pane] with its own exit, and resume once it has gone. A turn in flight is stopped first,
     *  and the stopped message Claude Code puts back, with anything he typed while it ran, is his: it is answered back
     *  to him, and emptied only on his say-so, never to get the move through. The prompt is read
     *  and `/exit` typed in the pane's turn, refused when anything was given to the session since the press came or
     *  it runs a turn the move did not stop, and nothing else is typed there until the client has left: a message
     *  that landed after `/exit` would reach the shell it leaves in front. A client that does not leave in time keeps
     *  the pane marked (PR #247's reviews), unless it is stopped at a question. */
    private suspend fun handOver(
        driving: SessionDriver,
        pane: SessionPane,
        pid: Long,
        move: Move,
        ask: MoveAsk,
    ): JsonReply {
        if (move.working) {
            asking(driving, pane, move)?.let { return it }
            if (!ask.permitsStop()) return stopChoice(ask)
        }
        // A legacy clear explicitly names the draft visible at the start of this request. It never
        // covers text restored by Stop or typed while we waited in the pane's queue.
        val draft = beforeStop(ask, move)
        if (move.working) stopTurn(driving, pane, move, ask)?.let { return it }
        asking(driving, pane, move)?.let { return it }
        var clear = false
        val exit = object : PaneTurns.Exit {
            override val process = move.process

            override fun check(): JsonReply? = changed(move, ask) ?: lookup.live(move.session).let { now ->
                val state = now?.status?.state
                when {
                    // a draft written since the plan, such as one the model wrote in the turn the move stopped: the
                    // person's to send or discard, whatever else holds the session now, so it is named first
                    now != null && drive.feedback.unsent(now) -> Refusals.reply(
                        HttpStatusCode.Conflict,
                        "$FEEDBACK_HELD. Review it in the terminal before moving.",
                        Refusal.FEEDBACK,
                    )
                    // working now, on a turn the move did not stop: one the person started in the terminal itself,
                    // which splice's count does not see. A turn the move stopped already reads stopped here
                    // (RegistryHandover).
                    state in busy -> Refusals.reply(
                        HttpStatusCode.Conflict,
                        "A new turn started. The move will need to wait for that turn.",
                        Refusal.WORKING,
                    )
                    // background shells a stopped turn left running, or ones started since: /exit would stop them
                    state == RUNNING_SHELLS -> Refusals.reply(
                        HttpStatusCode.Conflict,
                        "The client has background work that would end on exit.",
                        Refusal.WORKING,
                    )
                    now?.status?.waitingFor != null -> question()
                    else -> {
                        val held = drive.drafted(move.session)
                        clear = ask.request.clear && draft != null && draftText(held) == draft
                        held.takeUnless { clear }
                    }
                }
            }

            // a question can come up after [asking] let the pane go, before the registry names it
            override fun blocked(): JsonReply? = question().takeIf { drive.asks(driving, pane) }

            override fun keys(): JsonReply? = Cancellables.runCatchingCleanup {
                if (clear) driving.terminal.press(pane, SessionKey.CLEAR)
                driving.terminal.send(pane, EXIT_COMMAND)
            }.exceptionOrNull()?.let(resume::refusedByTerminal)

            override suspend fun left(): Boolean = handover.left(move.session, pid, EXIT_SECONDS)

            override fun asks(): Boolean = drive.asks(driving, pane)

            override fun stayed(): JsonReply = Refusals.reply(
                HttpStatusCode.GatewayTimeout,
                "The original client is still exiting after ${EXIT_SECONDS}s. Keep waiting or inspect its terminal.",
                Refusal.EXITING,
            )
        }
        return drive.turns.leave(pane, move.session, again(driving, move), exit) ?: resume.resume(driving, pane, move)
    }

    /** Stop the turn in flight, its key typed in the pane's turn once nothing [changed]; null once it has stopped. A
     *  turn given to the session after the press came is not the one the move decided to stop (sixth review). */
    private suspend fun stopTurn(driving: SessionDriver, pane: SessionPane, move: Move, ask: MoveAsk): JsonReply? {
        drive.turns.ending(pane, move.session, again(driving, move)) {
            changed(move, ask) ?: checkedStop(driving, pane, move, ask)
        }?.let { return it }
        if (!handover.stopped(move.session, STOP_SECONDS)) {
            return Refusals.reply(
                HttpStatusCode.GatewayTimeout,
                "The turn is still stopping after ${STOP_SECONDS}s. Keep waiting or inspect its terminal.",
                Refusal.STOPPING,
            )
        }
        return null
    }

    /** The refusal when the client is stopped at a question on its screen, such as one an earlier `/exit` left there:
     *  another `/exit` would take its focused answer, which is the person's to choose. A pane still being left is not
     *  refused, since nothing is typed there and the wait that follows is what ends its mark ([PaneTurns.leave]). */
    private fun asking(driving: SessionDriver, pane: SessionPane, move: Move): JsonReply? =
        drive.turns.ending(pane, move.session, again(driving, move)) {
            question().takeIf { drive.asks(driving, pane) }
        }

    private fun checkedStop(driving: SessionDriver, pane: SessionPane, move: Move, ask: MoveAsk): JsonReply? {
        val record = lookup.live(move.session) ?: return identity.changed()
        return when {
            record.status.waitingFor != null || drive.asks(driving, pane) -> question()
            record.status.state !in busy -> null
            identity.turnAt(record, ask.seen) != ask.turn -> identity.changed()
            else -> Cancellables.runCatchingCleanup { driving.terminal.press(pane, SessionKey.STOP) }
                .exceptionOrNull()?.let(resume::refusedByTerminal)
        }
    }

    private fun stopChoice(ask: MoveAsk): JsonReply = JsonReply(
        HttpStatusCode.Conflict,
        buildJsonObject {
            put("reason", Refusal.WORKING.key)
            put("error", "A turn is running. Wait for it to finish, stop that turn and move, or cancel the move.")
            put("stop_turn", ask.turn)
        }.toString(),
    )

    private fun beforeStop(ask: MoveAsk, move: Move): String? {
        if (!ask.request.clear) return null
        return ask.request.draft ?: draftText(drive.drafted(move.session))
    }

    private fun draftText(reply: JsonReply?): String? = reply?.let {
        JsonScalars.str(JsonScalars.objectOrNull(Json, it.body), "draft")
    }

    private fun question(): JsonReply = Refusals.reply(
        HttpStatusCode.Conflict,
        "The session is waiting on an answer. Answer it in the terminal to continue.",
        Refusal.QUESTION,
    )

    /** Why the move stops in its pane's turn before a key goes, or null: anything given to the session since the
     *  press came, or a running client other than [Move.process], the one the move read, such as the same session
     *  resumed in that pane meanwhile, even under the same pid. The Stop, the `/exit`, the pane's mark and the wait
     *  all name that process, so another is refused rather than typed to or waited on (PR #247's sixth and seventh
     *  reviews). */
    private fun changed(move: Move, ask: MoveAsk): JsonReply? = when {
        drive.turns.acts(move.session) != ask.seen -> Refusals.reply(
            HttpStatusCode.Conflict,
            "it was given something while the move waited its turn, so nothing was started on ${move.head}",
            Refusal.WORKING,
        )
        move.process?.sameAs(lookup.live(move.session)?.process) != true ->
            Refusals.reply(
                HttpStatusCode.Conflict,
                "The client changed during the move. Check the new session before applying this destination.",
                Refusal.PANE_TAKEN,
            )
        else -> null
    }

    /** [move]'s session located anew, as its pane's turn checks it before a key goes. */
    private fun again(driving: SessionDriver, move: Move): PaneTurns.Relocate =
        PaneTurns.Relocate { drive.locate(driving, move.session, MOVE_NOT_OURS, MOVE_CLOSED) }
}
