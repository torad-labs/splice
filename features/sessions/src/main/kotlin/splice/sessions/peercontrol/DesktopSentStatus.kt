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

private const val DELIVERED = "delivered"
private const val ACCEPTED = "accepted"
private const val STATUS = "status"

internal class DesktopSentStatus(private val parts: PeerParts) {

    /** [record], [sender]'s newest send under [id], with what a Project chat it went to knows of it. */
    fun of(sender: String, id: String, record: JsonObject): JsonObject {
        val mail = parts.mail ?: return record
        val target = record["to"] as? JsonObject
        val peer = JsonScalars.str(target, "name")?.takeIf { it.startsWith("dp-") } ?: return record
        val seq = seqOf(mail, peer, id, sender)
        return when (JsonScalars.str(record, STATUS)) {
            ACCEPTED, "queued" -> arrived(mail, peer, seq, sender, record)
            DELIVERED -> if (seq != null && untouched(mail, peer, seq, id, sender)) unread(record) else record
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

    /** The chat got the message when its command started, or when the chat acknowledged it: the receipt says which. */
    private fun arrived(mail: PeerMail, peer: String, seq: Long?, sender: String, record: JsonObject): JsonObject {
        val id = JsonScalars.str(record, "msgId").orEmpty()
        val started = parts.desktopDelivery?.confirmedAt(peer, id, sender)
        val at = started ?: acknowledgedAt(mail.acknowledged(peer), id, seq, sender, record) ?: return record
        return buildJsonObject {
            record.forEach { (key, value) -> put(key, value) }
            put(STATUS, DELIVERED)
            put("reason", JsonNull)
            putJsonObject("receipt") {
                put(STATUS, DELIVERED)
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
        put(STATUS, ACCEPTED)
        put("reason", JsonNull)
        put("receipt", JsonNull)
    }
}
