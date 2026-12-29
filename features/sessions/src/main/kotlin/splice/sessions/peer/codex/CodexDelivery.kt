// NEW: Oct 27, 2026 (docs/peers.md, "A Codex thread as a peer"): a codex peer's helper hands each message its inbox
// journaled to the thread, in seq order and one at a time. The text goes in Claude Code's own envelope, so the thread
// reads who sent it and can answer with `splice peer send`; the msg_id goes as the input's client id, which the
// thread's history keeps. Nothing is handed over twice: a message whose request went out and got no answer is
// journaled `unconfirmed` and left alone, and one interrupted by the helper's own death is settled from its journaled
// outcome, or from the thread's history when it has none. A message Codex refused gets a `dropped` receipt, so its
// sender learns the thread never saw it.
package splice.sessions.peer.codex

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.sessions.note.PeerWire
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSender

// why: the journal is read 50 records at a time, as the webhook pusher reads it, so one read stays small.
private const val CODEX_BATCH = 50

// why: spec 1.2, a receipt's detail is at most 200 characters.
private const val CODEX_RECEIPT_DETAIL_CHARS = 200

private const val MESSAGE_KIND = "message"

/** Where a codex peer's refusals go: a receipt to the sender of the message Codex did not take. */
internal class CodexReturns(private val outbox: PeerOutbox, private val self: PeerSender) {
    internal suspend fun receipt(record: JsonObject, status: DeliveryStatus, detail: String? = null): Boolean {
        val address = JsonScalars.str(record["from"] as? JsonObject, "address") ?: return false
        val id = JsonScalars.str(record, "id") ?: return false
        return outbox.receipt(address, id, status, detail?.take(CODEX_RECEIPT_DETAIL_CHARS), self)
    }
}

/** Hands one codex peer's journaled messages to its [thread]. */
internal class CodexDelivery(
    private val journal: PeerJournal,
    private val thread: CodexThread,
    private val returns: CodexReturns,
    private val log: LogSink,
) {
    private val ledger = CodexLedger(journal)

    /** Settles an interrupted hand-over, then hands over every message past the cursor and each one that arrives, until
     *  a request cannot go out. Answers why it stopped. */
    public suspend fun run(): String {
        settle()
        ledger.serving()
        var stopped: String? = null
        while (stopped == null) {
            val page = journal.read(ledger.cursor(), CODEX_BATCH, setOf(MESSAGE_KIND))
            if (page.items.isEmpty()) journal.awaitMessage(forCodex = true)
            stopped = page.items.firstNotNullOfOrNull { record -> handOver(record) }
        }
        return stopped
    }

    /** The last helper's last hand-over, when it stopped before the cursor passed it. One whose outcome is journaled is
     *  done. One journaled only as `issuing` is settled from the thread's history: `started` when the history holds the
     *  message, `unconfirmed` otherwise. Neither is sent again. One that never went out is still to be handed over. */
    private suspend fun settle() {
        val last = ledger.unsettled() ?: return
        if (last.outcome == CodexOutcome.ISSUING) settleFromHistory(last.message)
        if (last.outcome != CodexOutcome.UNSENT) ledger.advance(last.message.seq)
    }

    private suspend fun settleFromHistory(open: CodexMessage) {
        val held = thread.holds(open.id)
        if (held == true) {
            ledger.step(open, CodexOutcome.STARTED, detail = "found in the thread's history after a restart")
        } else {
            val why = if (held == null) "its history could not be read" else "its history does not hold it"
            val detail = "the helper stopped mid-request and $why; not sent again"
            ledger.step(open, CodexOutcome.UNCONFIRMED, detail = detail)
        }
    }

    /** One message to the thread; why the hand-overs stop, or null to go on. */
    private suspend fun handOver(record: JsonObject): String? {
        val seq = JsonScalars.long(record, "seq") ?: return null
        val id = JsonScalars.str(record, "id")
        if (id == null) {
            ledger.advance(seq)
            return null
        }
        val message = CodexMessage(seq, id)
        ledger.step(message, CodexOutcome.ISSUING)
        return when (val start = thread.startTurn(id, envelope(record))) {
            is TurnStart.Started -> {
                returns.receipt(record, DeliveryStatus.DELIVERED)
                finish(message, CodexOutcome.STARTED, start.turnId, null)
            }
            is TurnStart.Unknown -> {
                returns.receipt(record, DeliveryStatus.UNCONFIRMED, "the Codex thread did not confirm the message")
                finish(message, CodexOutcome.UNCONFIRMED, null, start.reason)
            }
            is TurnStart.Refused -> {
                val detail = "the Codex thread did not take it: ${start.reason}"
                if (!returns.receipt(record, DeliveryStatus.DROPPED, detail)) {
                    note("a dropped receipt for $id could not be sent")
                }
                finish(message, CodexOutcome.TURN_REFUSED, null, start.reason)
            }
            is TurnStart.NotSent -> {
                returns.receipt(record, DeliveryStatus.DROPPED, "the Codex thread could not be reached")
                ledger.step(message, CodexOutcome.UNSENT, detail = start.reason)
                start.reason
            }
        }
    }

    private fun finish(message: CodexMessage, outcome: String, turn: String?, detail: String?): String? {
        ledger.step(message, outcome, turn, detail)
        ledger.advance(message.seq)
        return null
    }

    /** The text as a Claude Code session reads a peer message: who sent it, then the text. The address is the one a
     *  reply goes to, which for a Claude Code sender is its session and not the return helper its receipts go to. */
    private fun envelope(record: JsonObject): String {
        val from = record["from"] as? JsonObject
        val address = (JsonScalars.str(from, "replyTo") ?: JsonScalars.str(from, "address"))
            ?.takeIf(PeerWire::attributeSafe)
        val name = JsonScalars.str(from, "name") ?: JsonScalars.str(from, "claimedName")
        return PeerWire.envelope(
            JsonScalars.str(record, "text").orEmpty(),
            address,
            name?.takeIf(PeerWire::attributeSafe) ?: "peer",
        )
    }

    private fun note(reason: String) {
        log("[peers] ${LogSafe.str(reason)}")
    }
}
