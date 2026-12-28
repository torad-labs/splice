// NEW: Oct 15, 2026 (the splice manager) — POST /api/manager/start once its folder is ready: never a second manager.
//
// A manager already running is answered as it is, and one the pointer does not name yet is adopted: he started it in
// the folder himself. A start that stopped on a question waits on that same pane again. Else a transcript is resumed
// with `-r <id>`, or a new session starts with `--session-id <id> --name splice-manager`. Both carry the selected
// gateway model when there is one. The pointer keeps the choice before the terminal opens, so a second start finds
// it; a start that did not come up gives the id back and keeps the choice.
package splice.sessions.manager

import io.ktor.http.HttpStatusCode
import splice.core.topology.DOOR_SEGMENT
import splice.http.JsonReply
import splice.sessions.http.NO_TERMINAL_TO_DRIVE
import splice.sessions.http.Refusal
import splice.sessions.http.Refusals
import splice.sessions.http.teams.StartCommand
import java.nio.file.Path
import java.util.UUID

private const val MANAGER_NAME = "splice-manager"
internal const val PICK_A_HEAD = "pick one of the heads the manager offers"

/** The head a start runs on with its command, or the refusal that says why there is none. */
private sealed class Pick {
    class Ready(val head: String, val argv: List<String>, val model: String?) : Pick()

    class Refused(val reply: JsonReply) : Pick()
}

internal class ManagerStart(
    private val ports: ManagerDrive,
    private val pointers: ManagerPointerStore,
    private val lookup: ManagerLookup,
    private val replies: ManagerReplies,
) {
    private val launch = ManagerLaunch(ports, lookup)

    /** A selection applies only when opening a terminal, never to a manager that is already running. */
    suspend fun start(folder: Path, asked: String?, model: String?): JsonReply {
        val pointer = pointers.read()
        val resume = when (val found = lookup.find(folder, pointer)) {
            is ManagerFound.Live -> return if (found.record == null) {
                rewait(folder, pointer, found.session)
            } else {
                adopt(folder, pointer, found)
            }
            is ManagerFound.Resumable -> found.session
            ManagerFound.Off -> null
        }
        val selector = model.takeIf { asked == DOOR_SEGMENT } ?: pointer?.model
        return when (val pick = pick(asked ?: pointer?.head, selector)) {
            is Pick.Refused -> pick.reply
            is Pick.Ready -> open(folder, pointer, pick, resume)
        }
    }

    /** The running manager, recorded as the pointer's with his yes when it is not yet. */
    private fun adopt(folder: Path, pointer: ManagerPointer?, found: ManagerFound.Live): JsonReply {
        val adopted = pointers.agreed(pointer, found.session, found.record?.head ?: pointer?.head)
        if (adopted != pointer) pointers.write(adopted)
        return replies.state(folder)
    }

    /** A start that stopped on a question waits on that same pane again, its clock starting over. */
    private suspend fun rewait(folder: Path, pointer: ManagerPointer?, session: String): JsonReply {
        val driving = ports.drive.driver()
        val pane = driving?.panes?.paneFor(session)
        if (driving == null || pane == null) return replies.state(folder)
        val agreed = pointers.agreed(pointer, session, pointer?.head)
        return settle(folder, agreed, session, launch.await(driving, session, pane, folder))
    }

    private suspend fun pick(head: String?, selector: String?): Pick {
        val key = if (head == DOOR_SEGMENT) head else replies.known(head)
        if (key == null) return Pick.Refused(replies.refuse(PICK_A_HEAD, Refusal.HEAD_UNKNOWN))
        val model = selector.takeIf { key == DOOR_SEGMENT }
        return when (val command = ports.commands.forSelection(key, model)) {
            is StartCommand.Refused -> {
                val reason = if (key == DOOR_SEGMENT && command.fix == null) Refusal.REFUSED else Refusal.NOT_INSTALLED
                Pick.Refused(replies.refuse(command.reason, reason))
            }
            is StartCommand.Ready -> Pick.Ready(key, command.argv, model)
        }
    }

    private suspend fun open(folder: Path, pointer: ManagerPointer?, pick: Pick.Ready, resume: String?): JsonReply {
        val driving = ports.drive.driver()
            ?: return Refusals.reply(HttpStatusCode.ServiceUnavailable, NO_TERMINAL_TO_DRIVE, Refusal.NO_TERMINAL)
        val session = resume ?: UUID.randomUUID().toString()
        val flags = resume?.let { listOf("-r", it) } ?: listOf("--session-id", session, "--name", MANAGER_NAME)
        val argv = pick.argv + flags + pick.model?.let { listOf("--model", it) }.orEmpty()
        val agreed = pointers.agreed(pointer, session, pick.head, pick.model)
        pointers.write(agreed)
        return settle(folder, agreed, pointer?.sessionId, launch.open(driving, session, argv, folder))
    }

    /** The pointer after a start: the id it came up under; or, when it did not come up, the id it had [before]. */
    private fun settle(folder: Path, agreed: ManagerPointer, before: String?, up: ManagerUp): JsonReply = when (up) {
        is ManagerUp.Up -> {
            pointers.write(agreed.copy(sessionId = up.session))
            replies.state(folder)
        }
        // the page reads the question off /api/sessions/{id}/screen and answers it through .../answer, on his click
        is ManagerUp.Asked -> replies.state(folder, HttpStatusCode.Accepted)
        is ManagerUp.Missed -> {
            pointers.write(agreed.copy(sessionId = before))
            up.reply
        }
    }
}
