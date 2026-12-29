// NEW: Oct 27, 2026 (docs/peers.md, "A Codex thread as a peer"): what a codex peer writes in its journal beside the
// messages it receives. Each hand-over of a message to the thread is journaled as `issuing` before the request goes out
// and then as how it ended, so a helper that dies between the two leaves a record of a request whose outcome nobody
// saw. When the thread closes or unloads, or its app-server goes away, the helper journals `ended`, and the daemon's
// supervisor revokes a peer whose helper died that way rather than starting it again.
package splice.sessions.peer.codex

import splice.core.util.JsonScalars
import splice.sessions.peer.journal.JournalRecords
import splice.sessions.peer.journal.PeerJournal

/** The outcomes a codex record carries, as the journal spells them. */
internal object CodexOutcome {
    const val ISSUING: String = "issuing"
    const val STARTED: String = "started"
    const val TURN_REFUSED: String = "refused"
    const val UNCONFIRMED: String = "unconfirmed"
    const val UNSENT: String = "unsent"
    const val THREAD_ENDED: String = "ended"
    const val SERVING: String = "serving"
}

/** A journaled message as a hand-over names it: its seq and its msg_id, which Codex keeps as the input's client id. */
internal data class CodexMessage(val seq: Long, val id: String)

/** The newest step the journal holds of handing over [message]. */
internal data class CodexStep(val message: CodexMessage, val outcome: String) {
    /** Codex answered, or its answer was given up on: the message is not handed over again. */
    val finished: Boolean get() = outcome != CodexOutcome.ISSUING && outcome != CodexOutcome.UNSENT
}

/** One codex peer's records in its [journal]. */
internal class CodexLedger(private val journal: PeerJournal) {
    /** Converts an existing inbox without replaying acknowledged mail or hiding an interrupted hand-over. */
    public fun inheritAcknowledgedInbox() {
        if (journal.scanner.lastHandOver() == null) journal.cursors.inheritReadForCodex()
    }

    /** The thread can no longer be reached: the helper is about to stop, and the peer is to be revoked. */
    public fun ended(reason: String) {
        journal.appendCodex(JournalRecords.CodexEntry(null, null, CodexOutcome.THREAD_ENDED, null, reason))
    }

    /** The helper reached its thread: an `ended` journaled by an earlier life of the peer no longer stands. */
    public fun serving() {
        journal.appendCodex(JournalRecords.CodexEntry(null, null, CodexOutcome.SERVING, null, null))
    }

    /** When the newest codex record says the thread ended, or null when it says anything else or there is none. */
    public fun endedAt(): Long? = journal.scanner.lastCodex()
        ?.takeIf { JsonScalars.str(it, "outcome") == CodexOutcome.THREAD_ENDED }
        ?.let { JsonScalars.long(it, "at") }

    internal fun step(message: CodexMessage, outcome: String, turn: String? = null, detail: String? = null) {
        journal.appendCodex(JournalRecords.CodexEntry(message.seq, message.id, outcome, turn, detail))
    }

    /** The last hand-over when the cursor has not passed it: the last helper stopped before it moved the cursor. */
    internal fun unsettled(): CodexStep? = lastStep()?.takeIf { it.message.seq > cursor() }

    /** The seq of the last message handed over. A cursor file that holds no number is answered from the journal:
     *  messages go in seq order, so every one before the last hand-over is done, and that one too once it finished. */
    internal fun cursor(): Long = journal.cursors.codex()
        ?: lastStep()?.let { if (it.finished) it.message.seq else it.message.seq - 1 }
        ?: 0L

    private fun lastStep(): CodexStep? {
        val last = journal.scanner.lastHandOver()
        val ref = JsonScalars.long(last, "ref")
        val id = JsonScalars.str(last, "id")
        val outcome = JsonScalars.str(last, "outcome").orEmpty()
        return if (ref != null && id != null) CodexStep(CodexMessage(ref, id), outcome) else null
    }

    internal fun advance(to: Long) {
        journal.cursors.advanceCodex(to)
    }
}
