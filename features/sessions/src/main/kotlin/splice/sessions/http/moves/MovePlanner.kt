// Split out of SessionContinue.kt (Wave 6): what a Continue on or relaunch press decides before
// anything is read from its pane or typed.
package splice.sessions.http.moves

import io.ktor.http.HttpStatusCode
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.DOOR_SEGMENT
import splice.http.JsonReply
import splice.sessions.http.Refusal
import splice.sessions.http.Refusals
import splice.sessions.http.SessionDrive
import splice.sessions.http.teams.StartCommand
import splice.sessions.http.teams.StartCommands
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionSource
import java.nio.file.Files
import java.nio.file.Path

// why: Claude Code 2.1.310's word for a client idle at its prompt with background shells running, which its own session
// list counts as working. Its /exit answers "Background work is running" with "Exit and stop tasks" focused.
internal const val RUNNING_SHELLS = "shell"
private const val RELAUNCH_WORKING =
    "the current turn is still running. Use splice sessions relaunch --when-idle to wait"
private const val MOVE_BACKGROUND = "the client has background work that would end on exit"
internal const val FEEDBACK_HELD = "it holds a feedback draft that has not been sent"
private const val FEEDBACK_UNSENT =
    "$FEEDBACK_HELD, and its /exit would ask whether to send or discard it; do that in its terminal first"
private const val RELAUNCH_NO_HEAD = "it runs on no splice command, so there is none to relaunch it on"

/** [session]'s running registration, the one its pane is located by, never an exited one listed beside it. With
 *  [orExited], the exited one when none runs, which a move plans from and takes into a new terminal. */
internal class MoveLookup(private val registry: SessionSource?) {
    fun live(session: String, orExited: Boolean = false): SessionRecord? {
        val records = registry?.read().orEmpty().filter { it.sessionId == session }
        return records.firstOrNull { it.availability != SessionAvailability.GONE }
            ?: records.firstOrNull()?.takeIf { orExited }
    }
}

/** The model a session's row reported, read at the moment Continue on or a relaunch was asked for, before it ends
 *  the session's client. */
public fun interface MovingSessionModel {
    public operator fun invoke(record: SessionRecord): String?
}

internal class MovePlanner(
    private val drive: SessionDrive,
    private val commands: StartCommands,
    registry: SessionSource?,
    private val home: Path,
    private val ledger: MoveLedger,
    /** The model and the command each running session was started with: what a relaunch starts it on again, and what a
     *  door session goes back to when its move does not come back. */
    private val relaunches: SessionRelaunches = NoRelaunches,
) {
    private val lookup = MoveLookup(registry)
    private val busy = setOf("working", "busy")

    /** What a press asks for: the session onto another command or model, or launched again as it runs. */
    internal sealed class Wanted {
        data class Onto(val head: String, val model: String?) : Wanted()

        data object Relaunch : Wanted()
    }

    /** A move ready to make, or the reply that refuses it. */
    internal sealed class Outcome {
        data object Unchanged : Outcome()
        class Refused(val reply: JsonReply) : Outcome()

        class Go(val move: Move) : Outcome()
    }

    /** What a press decides before anything is read from its pane or typed: the move it makes, or why not now. */
    suspend fun plan(session: String, wanted: Wanted): Outcome = when (wanted) {
        is Wanted.Onto -> onto(session, wanted)
        Wanted.Relaunch -> relaunch(session)
    }

    /** Resolve the user's explicit choice before touching the old client, including when it is busy. */
    private suspend fun onto(session: String, wanted: Wanted.Onto): Outcome {
        val (head, model) = wanted
        val record = lookup.live(session, orExited = true)
            ?: return Outcome.Refused(Refusals.reply(HttpStatusCode.NotFound, "no such session: $session"))
        if (record.head == head && model == null) {
            return refused("it already runs on $head; pick another model on it")
        }
        val target = when (val selected = commands.forSelection(head, model, session)) {
            is StartCommand.Refused -> return refused(selected.reason)
            is StartCommand.Ready -> selected
        }
        return select(record, wanted, target)
    }

    private fun select(record: SessionRecord, wanted: Wanted.Onto, target: StartCommand.Ready): Outcome {
        val door = (record.route as? SessionRoute.Door)?.door
        val live = record.availability != SessionAvailability.GONE
        val selected = target.gateway?.takeIf { live && door != null && door.machine == null }
        if (selected != null && relaunches.model(record) in selected.names) return Outcome.Unchanged
        (draftHeld(record) ?: notNow(record))?.let { return it }
        val next = if (selected != null) {
            relaunches.command(record, wanted.model, target)
        } else {
            StartCommand.Ready(target.argv + resumed(checkNotNull(record.sessionId), wanted.model))
        }
        return planOnto(record, wanted, next)
    }

    /** A relaunch: [session]'s running client, started again as it was started, only between its turns. A draft it
     *  holds is named before anything else that leaves it where it is ([draftHeld]). */
    private fun relaunch(session: String): Outcome {
        val record = lookup.live(session)
            ?: return Outcome.Refused(Refusals.reply(HttpStatusCode.NotFound, "no running session: $session"))
        // a door session is relaunched as a head's is, and comes back on the door it ran on (door-sessions)
        val head = record.launchedOn
        return draftHeld(record) ?: when {
            head == null -> refused(RELAUNCH_NO_HEAD, Refusal.HEAD_UNKNOWN)
            record.status.state in busy -> refused(RELAUNCH_WORKING, Refusal.WORKING)
            // its /exit would ask him whether to stop that work, and a relaunch stops nothing of his
            record.status.state == RUNNING_SHELLS -> refused(MOVE_BACKGROUND, Refusal.WORKING)
            else -> asItWas(session, record, head)
        }
    }

    /** [record] started again on the command it was started with and the model its row reports, in the pane it
     *  runs in, or why not now: its client cannot be ended now ([notNow]), or splice cannot read that command
     *  back, and then nothing is ended, since there would be nothing to start. */
    private fun asItWas(session: String, record: SessionRecord, head: String): Outcome {
        notNow(record)?.let { return it }
        val model = relaunches.model(record)
        return when (val command = relaunches.command(record, model)) {
            is StartCommand.Refused -> refused(command.reason)
            is StartCommand.Ready -> {
                ledger.leaving(record, head, model)
                Outcome.Go(
                    Move(
                        session = session,
                        head = head,
                        back = WayBack(head, command.argv, command.argv),
                        argv = command.argv,
                        folder = folder(record),
                        // a relaunch waits for his turn to end, so the client it ends runs none
                        leaving = Leaving(record.process, working = false),
                        relaunch = true,
                    ),
                )
            }
        }
    }

    /** [record] moved onto [head] and [model], or why not now: it holds a feedback draft ([draftHeld]), its client
     *  cannot be ended now ([notNow]), or the command cannot start. */
    private fun planOnto(record: SessionRecord, wanted: Wanted.Onto, command: StartCommand): Outcome {
        val (head, model) = wanted
        val session = checkNotNull(record.sessionId)
        val running = record.availability != SessionAvailability.GONE
        return when (command) {
            is StartCommand.Refused -> refused(command.reason)
            is StartCommand.Ready -> {
                ledger.leaving(record, head, model)
                Outcome.Go(
                    Move(
                        session = session,
                        head = head,
                        back = wayBack(session, record),
                        argv = command.argv,
                        relaunch = head == DOOR_SEGMENT,
                        folder = folder(record),
                        leaving = record.process.takeIf { running }
                            ?.let { Leaving(it, record.status.state in busy) },
                    ),
                )
            }
        }
    }

    /** What [record] goes back to if its move does not come back, on the model its row reports, read now since a door
     *  session's command is read from the client the move ends: a head's session on its head's own command, and a door
     *  session on the one it was started with, which goes to the same door. splice knows no command that started any
     *  other, so the person is only told the line that resumes it. */
    private fun wayBack(session: String, record: SessionRecord): WayBack {
        val model = relaunches.model(record)
        val resume = resumed(session, model)
        return when (val route = record.route) {
            is SessionRoute.Head -> {
                val program = (commands.forHead(route.key) as? StartCommand.Ready)?.argv
                // the name the command is linked as, else its head's key
                val name = program?.let { Path.of(it.first()).fileName.toString() } ?: route.key
                WayBack(route.key, program?.plus(resume), listOf(name) + resume)
            }
            is SessionRoute.Door -> {
                val argv = (relaunches.command(record, model) as? StartCommand.Ready)?.argv
                WayBack(DOOR_SEGMENT, argv, argv ?: (listOf(route.door.command) + resume))
            }
            SessionRoute.Direct, SessionRoute.Unknown ->
                WayBack(CLAUDE_COMMAND, null, listOf(CLAUDE_COMMAND) + resume)
        }
    }

    /** The words that resume [session] by its id, on [model] when one is known. */
    private fun resumed(session: String, model: String?): List<String> =
        listOf("-r", session) + model?.let { listOf("--model", it) }.orEmpty()

    /** The folder [record] runs in, or the daemon's own home when that folder is gone. */
    private fun folder(record: SessionRecord): String =
        record.process.cwd?.takeIf { Files.isDirectory(Path.of(it)) } ?: home.toString()

    /** Why a running [record] is left where it is before anything else is weighed, or null: it holds a feedback
     *  draft the person has not sent, which its `/exit` would ask them to send or discard. That is theirs to do
     *  whatever else holds the session, a turn, a question, background shells or no splice command, so the
     *  refusal names the draft (Oct 27, 2026). A client that has gone is asked nothing. */
    private fun draftHeld(record: SessionRecord): Outcome? = when {
        record.availability == SessionAvailability.GONE -> null
        drive.feedback.unsent(record) -> refused(FEEDBACK_UNSENT, Refusal.FEEDBACK)
        else -> null
    }

    /** Why a running [record]'s client cannot be ended now, or null: its `/exit` would land in a question, about
     *  an answer it waits on or about the background shells it runs, whose focused answer stops them. */
    private fun notNow(record: SessionRecord): Outcome? = when {
        record.availability == SessionAvailability.GONE -> null
        record.status.waitingFor != null ->
            refused("Answer the question in the session before moving.", Refusal.QUESTION)
        record.status.state == RUNNING_SHELLS -> refused(MOVE_BACKGROUND, Refusal.WORKING)
        else -> null
    }

    private fun refused(sentence: String, reason: Refusal? = null): Outcome =
        Outcome.Refused(Refusals.reply(HttpStatusCode.Conflict, sentence, reason))
}
