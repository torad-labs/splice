// NEW: Dec 29, 2026: how far a send to a Desktop Project chat got, read from the chat's own side. A receipt and an
// acknowledgment name a message by its id, and once both of the chat's journal files have rolled a writer can use an id
// again. So each is taken for the very message it was about: the journal row this writer's send is in now.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.util.JsonScalars
import splice.sessions.peer.journal.AcknowledgedMessage
import splice.sessions.peer.journal.JournalRecords
import splice.sessions.peer.store.PeerSubmission

private const val STATUS = "status"

internal class DesktopSentStatus(private val parts: PeerParts) {

    /** [record], [sender]'s newest send under [id], with what a Project chat it went to knows of it. */
    fun of(sender: String, id: String, record: JsonObject): JsonObject {
        val mail = parts.mail ?: return record
        val target = record["to"] as? JsonObject
        // A chat on another machine is `dp-…@machine`: its journal is there, so its receipt is all that is known here.
        val peer = JsonScalars.str(target, "name")?.takeIf { it.startsWith("dp-") && '@' !in it } ?: return record
        val seq = seqOf(mail, peer, id, sender)
        return when (JsonScalars.str(record, STATUS)) {
            PeerSubmission.ACCEPTED.wire, PeerSubmission.QUEUED.wire -> arrived(mail, peer, seq, sender, record)
            PeerSubmission.DELIVERED.wire -> {
                val earlier = if (seq == null) {
                    fromEarlier(mail, peer, sender, record)
                } else {
                    untouched(mail, peer, seq, id, sender)
                }
                if (earlier) unread(record) else record
            }
            else -> record
        }
    }

    /** The seq of the message [sender] has under [id] in [peer]'s journal, or null when it holds none of its. */
    private fun seqOf(mail: PeerMail, peer: String, id: String, sender: String): Long? =
        mail.seqOfMessage(peer, id)?.takeIf { seq ->
            val row = mail.inbox(peer, seq - 1L, 1, setOf("message")).items.singleOrNull()
            JsonScalars.long(row, "seq") == seq && JournalRecords.writer(row) == sender
        }

    /** The chat has neither read the message at [seq] nor started its command. A command's receipt goes before the read
     *  cursor moves, so the cursor alone does not say so. */
    private fun untouched(mail: PeerMail, peer: String, seq: Long, id: String, sender: String): Boolean =
        seq > mail.readCursor(peer) && parts.desktopDelivery?.confirmedAt(peer, id, sender) == null

    /** Whether the `delivered` receipt is for a message before this send, which the chat's journal does not hold. An
     *  acknowledgment since the send is its own. A receipt can come late, so while the journal reaches back to the send,
     *  whose own message is then still on its way there, it proves nothing. Once the journal has rolled past the send,
     *  or was purged and holds nothing, the receipt's time decides. */
    private fun fromEarlier(mail: PeerMail, peer: String, sender: String, record: JsonObject): Boolean {
        val id = JsonScalars.str(record, "msgId").orEmpty()
        if (acknowledgedAt(mail.acknowledged(peer), id, null, sender, record) != null) return false
        val sentAt = JsonScalars.long(record, "at") ?: 0L
        val oldestAt = JsonScalars.long(mail.inbox(peer, 0L, 1, inboxKinds).items.singleOrNull(), "at")
        val reachesBack = oldestAt != null && oldestAt <= sentAt
        val receiptAt = JsonScalars.long(record["receipt"] as? JsonObject, "at") ?: 0L
        return reachesBack || receiptAt < sentAt
    }

    /** The chat got the message when its command started, or when the chat acknowledged it: the receipt says which. */
    private fun arrived(mail: PeerMail, peer: String, seq: Long?, sender: String, record: JsonObject): JsonObject {
        val id = JsonScalars.str(record, "msgId").orEmpty()
        val started = parts.desktopDelivery?.confirmedAt(peer, id, sender)
        val at = started ?: acknowledgedAt(mail.acknowledged(peer), id, seq, sender, record) ?: return record
        return buildJsonObject {
            record.forEach { (key, value) -> put(key, value) }
            put(STATUS, PeerSubmission.DELIVERED.wire)
            put("reason", JsonNull)
            putJsonObject("receipt") {
                put(STATUS, PeerSubmission.DELIVERED.wire)
                put("source", if (started != null) "desktop" else "inbox")
                put("at", at)
            }
        }
    }

    /** When the chat acknowledged the message at [seq]. Without one the journal no longer holds it, or not yet: then an
     *  acknowledgment from before the send is of an earlier message. */
    private fun acknowledgedAt(
        acknowledged: List<AcknowledgedMessage>,
        id: String,
        seq: Long?,
        sender: String,
        record: JsonObject,
    ): Long? {
        val sentAt = JsonScalars.long(record, "at") ?: 0L
        val own = acknowledged.filter { it.id == id && it.writer == sender }
        return own.lastOrNull { if (seq == null) sentAt <= it.at else it.seq == seq }?.at
    }

    /** Nothing happened to the message yet, so the `delivered` receipt that came is for an earlier one under its id. */
    private fun unread(record: JsonObject): JsonObject = buildJsonObject {
        record.forEach { (key, value) -> put(key, value) }
        put(STATUS, PeerSubmission.ACCEPTED.wire)
        put("reason", JsonNull)
        put("receipt", JsonNull)
    }
}
