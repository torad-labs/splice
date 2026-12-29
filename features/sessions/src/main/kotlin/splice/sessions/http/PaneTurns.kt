// Split out of SessionDrive.kt (concentration): the per-pane serialization and /exit marks every act
// uses, shared by SessionDrive, SessionEnd and Continue on.
package splice.sessions.http

import io.ktor.http.HttpStatusCode
import splice.core.session.SessionPane
import splice.core.util.LruSizing
import splice.http.JsonReply
import splice.sessions.registry.PidAlive
import splice.sessions.registry.PidIdentity
import splice.sessions.registry.ProcPidIdentity
import splice.sessions.registry.SessionProcess
import java.util.concurrent.ConcurrentHashMap

/** One act at a time in a pane, from what it checks on the screen to its last key: two messages at once would each
 *  find the prompt empty, and one's paste or clear would land between the other's paste and its Enter. Say, answer,
 *  stop, End and Continue on all take a pane's turn here, and once `/exit` is typed into a pane for a session, nothing
 *  but that session's own End or move is typed there until its client is seen gone. */
// why: how many monitors the panes share, so two acts in one pane never interleave.
private const val PANE_TURNS = 64

// why: an End or a move compares a session's act numbers within the seconds it takes, or the turn a page is showing;
// this many other sessions are not acted on meanwhile, so the ones forgotten are sessions nobody is deciding on.
private const val ACTED_SESSIONS_KEPT = 256
private const val PANE_LEAVING = "it is ending, so nothing more is typed into its terminal"
private const val PANE_CHANGED = "its terminal changed while this waited its turn, so nothing was typed into it"

internal class PaneTurns(
    /** Whether a client process still runs: the operating system's answer, read for a pane whose exit wait ran out. */
    private val alive: PidAlive = PidAlive { pid -> pid > 0 && ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
    /** A pid's kernel start time, the registry's own reading: what tells a marked client from a later process under
     *  its pid. */
    private val identity: PidIdentity = ProcPidIdentity(),
) {
    /** Each monitor serializes the terminal calls it wraps and guards no state. */
    private val monitors = List(PANE_TURNS) { Any() }

    /** Each pane `/exit` was typed into, with the session and client process it was typed for: what lands after the
     *  client goes lands in whatever it leaves in front, a shell that would run it. The mark goes once the client is
     *  seen leaving, or stopped at a question it asks before it goes ([Exit.asks]), which only an answer typed there
     *  gets it past. Any other wait that ran out, or was cancelled, keeps it, since the client may still be going (PR
     *  #247's fourth review), until a later act finds that process gone, the way a client resumed in the same pane is
     *  reached again (fifth review). A mark with no process known stays until an End or a move sees it leave. */
    private val leaving = ConcurrentHashMap<String, Leaver>()

    /** The number of the last act each session was given, so an End or a move decided on an earlier look sees one land:
     *  the [ACTED_SESSIONS_KEPT] sessions acted on or asked about most recently. Read and changed holding itself. */
    private val acts =
        object : LinkedHashMap<String, Long>(LruSizing.INITIAL_CAPACITY, LruSizing.LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > ACTED_SESSIONS_KEPT
        }

    /** The acts given to every session together. Each act takes the next number and none is used twice, so a session
     *  forgotten and acted on again never reads as it did before. Changed holding [acts]. */
    private var given = 0L

    /** What a say, answer or stop gets in a pane being left. */
    private val refusedLeaving = InTurn { Refusals.reply(HttpStatusCode.Conflict, PANE_LEAVING, Refusal.ENDED) }

    /** What an End's or a move's Escape gets there: nothing typed, nothing refused. */
    private val nothing = InTurn { null }

    /** The number of the last act [session] was given, 0 for none: End and Continue on read it as the request arrives,
     *  before anything reads the session, and again in their turn, where another number is another act. */
    fun acts(session: String): Long = synchronized(acts) { acts[session] ?: 0L }

    /** Number an act on [session], in its pane's turn once nothing refused it and before its first key: a terminal
     *  call that fails may still have taken effect, as a send whose Enter tmux took before its reply was lost, so the
     *  attempt counts, not only a success (PR #247's sixth review). */
    fun acting(session: String) {
        synchronized(acts) { acts[session] = ++given }
    }

    /** [act] for [session] in [pane] holding its turn, once [again] (the session located anew inside the turn) still
     *  finds it there and no `/exit` was typed there for it: a client that exited, or a pane that came to hold another
     *  process, while this waited is refused, never typed into. Null when [act] went through; [act] counts itself with
     *  [acting] before its keys. */
    fun turn(pane: SessionPane, session: String, again: Relocate, act: InTurn): JsonReply? =
        held(pane, session, again, refusedLeaving, act)

    /** End's and Continue on's own keys before `/exit` (the Escape that stops a turn), in the same turn. In a pane
     *  already being left by [session]'s client, nothing is typed and null answers: that client is leaving, so there
     *  is nothing to stop, and the exit that follows waits on it ([leave]). */
    fun ending(pane: SessionPane, session: String, again: Relocate, act: InTurn): JsonReply? =
        held(pane, session, again, nothing, act)

    /** [exit]'s check and keys in [pane]'s turn, then its wait for the client to leave. From the keys on, [pane] is
     *  marked as being left by [session]'s [Exit.process] until the client is seen gone; a terminal that refused the
     *  keys may still have taken them, so it keeps the mark too. A pane another End or move already marked for this
     *  same client gets nothing typed again: once [Exit.check] still passes, this one waits on that client to leave, so
     *  a second `/exit` cannot land in the shell the first one leaves in front, and a request an act since made stale
     *  is still refused (PR #247's seventh and eighth reviews). A mark an earlier client of [session] left there, one
     *  still running, refuses it. Null once the client has left; else the refusal, or [Exit.stayed]. */
    suspend fun leave(pane: SessionPane, session: String, again: Relocate, exit: Exit): JsonReply? {
        var mark = Leaver(session, exit.process)
        val join = InTurn {
            exit.check() ?: run {
                val going = joined(pane, exit) ?: return@run refusedLeaving()
                mark = going
                null
            }
        }
        held(pane, session, again, join) {
            refused(exit) ?: run {
                leaving[pane.id] = mark
                exit.keys()
            }
        }?.let { return it }
        if (exit.left()) {
            leaving.remove(pane.id, mark)
            return null
        }
        if (exit.asks()) leaving.remove(pane.id, mark)
        return exit.stayed()
    }

    /** Why [exit]'s keys do not go now, or null; its screen is read last, closest to the keys. */
    private fun refused(exit: Exit): JsonReply? = exit.check() ?: exit.blocked()

    /** [act] in [pane]'s turn once [again] still finds [session] there; [beingLeft] instead while the pane is being
     *  left by [session]'s client. */
    private fun held(pane: SessionPane, session: String, again: Relocate, beingLeft: InTurn, act: InTurn): JsonReply? =
        synchronized(monitors[Math.floorMod(pane.id.hashCode(), PANE_TURNS)]) {
            val now = again()
            when {
                now.pane == null -> requireNotNull(now.refusal)
                now.pane != pane -> Refusals.reply(HttpStatusCode.Conflict, PANE_CHANGED, Refusal.PANE_TAKEN)
                stillLeaving(pane, session) -> beingLeft()
                else -> act()
            }
        }

    /** The mark [exit] waits on in a pane already being left: one another End or move typed `/exit` under for this
     *  same client. Null when the mark is an earlier client's, still running. */
    private fun joined(pane: SessionPane, exit: Exit): Leaver? =
        leaving[pane.id]?.takeIf { it.process?.sameAs(exit.process) == true }

    /** Whether [pane] is still being left by [session]'s client: marked for it, and that client, when known, not
     *  [gone]. A mark whose client has gone is dropped here, in the pane's turn. */
    private fun stillLeaving(pane: SessionPane, session: String): Boolean {
        val mark = leaving[pane.id]?.takeIf { it.session == session } ?: return false
        val gone = gone(mark.process)
        if (gone) leaving.remove(pane.id, mark)
        return !gone
    }

    /** Whether [client] has gone: its pid no longer runs, or another process runs under that pid now, told by the
     *  start times the client registered as the registry tells them (PidIdentity.reused; PR #247's eighth and ninth
     *  reviews). One with no pid known never goes here. */
    private fun gone(client: SessionProcess?): Boolean {
        val pid = client?.pid ?: return false
        return !alive(pid) || identity.reused(pid, client.procStart, client.startedAt)
    }

    /** A pane's `/exit` mark: the session it was typed for, and its client's process when the record knew one. */
    private data class Leaver(val session: String, val process: SessionProcess?)

    /** The session located anew inside its pane's turn, as SessionDrive.locate answers it. */
    fun interface Relocate {
        operator fun invoke(): SessionDrive.Located
    }

    /** What an act types once its pane's turn is held: the refusal that stopped it, or null once its keys went. */
    fun interface InTurn {
        operator fun invoke(): JsonReply?
    }

    /** What End and Continue on type to end a client, in the order [leave] runs it. */
    interface Exit {
        /** The client `/exit` is typed to, as the session's record knows it; one with no pid keeps the pane marked
         *  until an End or a move sees the client leave. */
        val process: SessionProcess?

        /** The refusal that keeps the keys from going, read inside the turn; null lets them go. */
        fun check(): JsonReply?

        /** The refusal when the screen shows a question the keys would answer, read last before they go; null lets them
         *  go. Not asked in a pane already being left, where nothing is typed and the wait goes on. */
        fun blocked(): JsonReply? = null

        /** `/exit` and what empties the prompt before it; the refusal when the terminal did not take them. */
        fun keys(): JsonReply?

        /** Whether the client left the pane within the route's wait. */
        suspend fun left(): Boolean

        /** Whether a client that did not leave is stopped at a question on its screen. */
        fun asks(): Boolean

        /** The answer when it did not. */
        fun stayed(): JsonReply
    }
}
