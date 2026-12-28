// Continue on's ledger, lifted out of SessionsWiring (concentration).
//
// WHAT A MOVE LEAVES BEHIND, for as long as it is in flight and nothing after it. Two records, both opened at the
// press and closed when the move ends, whichever way it ends:
//
//   THE MARK: the command and the model the session ran on before the press, read then, because the move is about
//   to end that client. A move that came back keeps it (ModelMoves.moved), so the transcript reads "Continued on
//   [to] · from [from]"; one that did not drops the mark its launch wrote, so the session's model is the one it went
//   on with and never the one it did not reach (move check 5).
//
//   THE FOLDER: which folder the session is moving out of (MovingTrust), so the launch can carry the trust granted
//   there. Claude Code keeps a home-folder trust for the session alone, so home is the one folder whose
//   grant leaves nothing to read; FolderTrust is what decides that, and this only says what is moving.
//
// ONE MOVE OF A SESSION AT A TIME (Oct 22, PR #247's second review). Sessions and the manager's head each build their
// own Continue on over this one ledger, so this is where a press finds a move already in flight and is refused. Both
// records are keyed by session, and only the move in flight writes or closes them: a second press never overwrites the
// first one's mark or closes it under it.
package splice.app.control.mount

import splice.client.resume.ModelMoves
import splice.client.resume.MovingTrust
import splice.core.session.transcript.ModelMove
import splice.core.topology.DOOR_SEGMENT
import splice.core.util.WallClock
import splice.sessions.http.moves.MoveLedger
import splice.sessions.http.moves.MovingSessionModel
import splice.sessions.manager.ManagerPointerStore
import splice.sessions.registry.SessionRecord
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Continue on's ledger over [moves] and [moving]. */
internal class ContinueLedger(
    private val moves: ModelMoves,
    private val moving: MovingTrust,
    private val manager: ManagerPointerStore,
    private val modelOf: MovingSessionModel,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) : MoveLedger {
    private val pending = ConcurrentHashMap<String, ModelMove>()

    /** The sessions with a move in flight, opened by [opens] and closed by [dropped]. */
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun opens(session: String): Boolean = inFlight.add(session)

    override fun leaving(record: SessionRecord, to: String, model: String?) {
        val id = record.sessionId ?: return
        val now = clock()
        val from = record.head
        pending[id] = ModelMove(null, model.orEmpty(), to, now, from, modelOf(record))
        // GatewayStartCommands has validated the exact selector. A door relaunch has no source head.
        val door = if (to == DOOR_SEGMENT && from != null) {
            model?.takeIf(String::isNotBlank)?.let { MovingTrust.DoorMove(from, it) }
        } else {
            null
        }
        record.process.cwd?.let { moving.granted(id, Path.of(it), now, door) }
    }

    override fun arrived(session: String, arrivedAs: String) {
        moving.done(session)
        // the mark goes on the session that came back: the launch's copy when the move crossed heads
        val move = pending.remove(session) ?: return
        // The stopped turn can finish after the press. Its ending still belongs to the old model.
        val landed = if (move.command == DOOR_SEGMENT) move.copy(movedAt = clock()) else move
        moves.moved(arrivedAs, landed, since = move.movedAt)
        // A relaunch without readable model evidence preserves the manager's saved selector.
        val changedModel = move.model.isNotBlank() && move.model != move.fromModel
        if (move.command == DOOR_SEGMENT && changedModel) {
            manager.read()?.takeIf { it.sessionId == session }?.let {
                manager.write(it.copy(sessionId = arrivedAs, head = DOOR_SEGMENT, model = move.model))
            }
        }
    }

    override fun failed(session: String) {
        moving.done(session)
        pending.remove(session)?.let { move -> move.command?.let { moves.unmoved(session, it, move.movedAt) } }
    }

    override fun dropped(session: String) {
        moving.done(session)
        pending.remove(session)
        inFlight.remove(session)
    }
}
