// NEW: Oct 10, 2026 (step 3, Continue on) — moving one session onto another command, by its own id.
//
//   POST /api/sessions/{id}/continue   {"head": "<key>", "model": "<id>"}   go on under that command's model
//   POST /api/sessions/{id}/relaunch                                       go on as it was, launched anew
//
// A move plans in MovePlanner, executes in HandoverExecutor and resumes in ResumeLauncher; this
// class keeps the public route surface and the one-at-a-time ledger around them.
//
// WHAT A MOVE IS. The session goes on under another head: Claude Code is ended where it runs and started again on the
// chosen command with `-r <id>`, and that launch's cross-head resume makes a copy of the session beside it under a new
// id, with its rows on the head's model (ResumeAcrossHeads, TranscriptModelRewrite), recording the joint the page
// draws (ModelMoves). The original is left as it was (V4-169). A move between heads
// is that explicit `-r` copy and nothing else (head isolation); the answer names the copy's id, which the page opens.
// A move to another model on the same command, whose rows all stay, goes on as the same session. Nothing is sent for
// the person: his next message runs on the new model.
//
// WHAT IS KEPT. A move that came back is handed to [MoveLedger] with what it left, the command and the model it ran on
// before he pressed, and that moment, so the transcript's mark reads "Continued on [to] · from [from]".
//
// The caller can keep an owner and retry when idle, or send stop_turn to interrupt the shown turn.
// WHAT IS REFUSED. A session waiting on an answer, one running background shells, one holding an unsent feedback
// draft, one already on that command with no other model picked, one splice cannot reach, one whose prompt holds
// words, and one already moving (see MovePlanner and HandoverExecutor for their reasons). The route answers:
//   200  it runs on the new command: session_id when it went on as a copy, unchanged when it already ran on it.
//   400  no command named.   404  no such session.   409  refused, and why.
//   502  the terminal did not take it, or the new command did not start.   503  no terminal.
//   504  it did not exit, or did not come back in time.
// A move that did not come back never leaves the agent ended: it goes on where it was, on the command and model it
// left, and the answer says so (MoveArrival).
package splice.sessions.http.moves

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import splice.core.util.JsonScalars
import splice.http.JsonReply
import splice.sessions.http.Refusals
import splice.sessions.http.SessionDrive
import splice.sessions.http.teams.StartCommands
import splice.sessions.registry.SessionSource
import java.nio.file.Path

public class SessionContinue(
    private val drive: SessionDrive,
    commands: StartCommands,
    handover: SessionHandover,
    registry: SessionSource?,
    home: Path,
    /** Where a move that came back is kept, with what it left, read before it leaves, and which session has a move in
     *  flight: one ledger under every Continue on, so a session moves once at a time from any of them. */
    private val ledger: MoveLedger,
    /** The model and the command each running session was started with: what a relaunch starts it on again, and what a
     *  door session goes back to when its move does not come back. */
    relaunches: SessionRelaunches = NoRelaunches,
) {
    /** Where a move ends: back on the command he picked, or on the one it left. */
    private val arrival = MoveArrival(handover, ledger, registry)
    private val requests = MoveRequests()
    private val identity = MoveIdentity()
    private val lookup = MoveLookup(registry)
    private val planner = MovePlanner(drive, commands, registry, home, ledger, relaunches)
    private val resume = ResumeLauncher(drive, arrival)
    private val executor = HandoverExecutor(drive, handover, resume, registry)

    /** POST .../continue's body: the command (`head`) and, optionally, the model on it. */
    public suspend fun moveJson(session: String, body: String): JsonReply {
        val obj = JsonScalars.objectOrNull(Json, body)
        val head = obj?.let { JsonScalars.str(it, "head") }?.takeIf(String::isNotBlank)
        if (obj == null || head == null) {
            return Refusals.reply(HttpStatusCode.BadRequest, "name the command to continue on")
        }
        val wanted = MovePlanner.Wanted.Onto(head, JsonScalars.str(obj, "model")?.takeIf(String::isNotBlank))
        return moving(session, requests.read(obj, wanted))
    }

    /** POST .../relaunch: the running session brought back as it was. It is ended where it runs and started again in
     *  that same pane, on the command it was started with, read back from its own process, so it stays in its own
     *  config folder and signed in, with its agent and every other option it was given and never its first prompt, and
     *  on the model its row reports. Key rotation (Oct 26, 2026): a session launched before the key helper holds a
     *  turn key a rotation strands, and the launch its own command makes reads the new one through the helper. A
     *  relaunch is splice's, never his, so it stops nothing: a working session is refused until its turn ends, one
     *  running background shells until they end, and one waiting on an answer, holding words he has not sent or
     *  holding a feedback draft the person has not sent is refused as a move is. A draft is what the refusal names
     *  whatever else holds the session. */
    public suspend fun relaunch(session: String, owner: String? = null): JsonReply =
        moving(session, MoveRequest(MovePlanner.Wanted.Relaunch, owner))

    /** Explicit programmatic move, including stopping the current turn. */
    public suspend fun move(session: String, head: String, model: String?, clear: Boolean = false): JsonReply =
        moving(session, MoveRequest(MovePlanner.Wanted.Onto(head, model), stop = true, clear = clear))

    private suspend fun moving(session: String, request: MoveRequest): JsonReply =
        requests.once(session, request) {
            val seen = drive.turns.acts(session)
            if (!ledger.opens(session)) return@once requests.movingAlready()
            try {
                runMove(session, request, seen)
            } finally {
                ledger.dropped(session)
            }
        }

    private suspend fun runMove(session: String, request: MoveRequest, seen: Long): JsonReply {
        val before = lookup.live(session)
        val owner = identity.owner(before?.process)
        // An explicit resume of an ended session must not move a replacement client.
        if (request.owner != null && request.owner != (owner ?: "ended")) return identity.changed()
        val ask = MoveAsk(request, seen, identity.turnAt(before, seen))
        val reply = when (val planned = planner.plan(session, request.wanted)) {
            MovePlanner.Outcome.Unchanged -> JsonReply(HttpStatusCode.OK, """{"unchanged":true}""")
            is MovePlanner.Outcome.Refused -> planned.reply
            is MovePlanner.Outcome.Go -> {
                if (identity.owner(planned.move.process) != owner) return identity.changed()
                executor.execute(planned.move, ask)
            }
        }
        return if (reply.status == HttpStatusCode.OK) {
            reply
        } else {
            requests.choices(reply, owner, before?.route, request.wanted)
        }
    }
}
