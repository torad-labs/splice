// NEW: Dec 29, 2026: the mail a Desktop Project chat acknowledged, by message id, in acknowledged.json beside the
// chat's journal. The read cursor alone does not say how a message came to be read, or whether its writer was told, so
// a daemon that starts reads here whose receipt it still owes. It is written before the read cursor moves: a message
// past the cursor was never acknowledged, whatever this file says.
package splice.sessions.peer.journal

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

private const val PEER_ACKNOWLEDGED_FILE = "acknowledged.json"

// why: a writer asks after a message soon after it was read. This many keep the file near 100 KB.
private const val TOLD_KEPT = 1_000

/** A message its chat acknowledged at [at]: [from] is the peer that wrote it, null when its sender was not checked, and
 *  [told] says that nothing more is owed to that peer. */
@Serializable
public data class AcknowledgedMessage(
    val seq: Long,
    val id: String,
    val from: String?,
    val at: Long,
    val told: Boolean = false,
)

/** The part of a journal one acknowledgment moved past: the messages after [after], up to and with [through]. */
public data class AcknowledgedRange(val after: Long, val through: Long)

/** The file itself. Every call is made under the read cursor's lock. */
internal class AcknowledgedMessages(dir: Path, private val files: PeerJournalFiles) {
    private val file: Path = dir.resolve(PEER_ACKNOWLEDGED_FILE)
    private val shape = ListSerializer(AcknowledgedMessage.serializer())

    val any: Boolean get() = Files.exists(file, LinkOption.NOFOLLOW_LINKS)

    /** The acknowledged messages up to [cursor], in seq order. */
    fun upTo(cursor: Long): List<AcknowledgedMessage> = read().filter { it.seq <= cursor }

    /** Adds [messages], all past [cursor], where the read cursor still stands; what the file held past it goes. */
    fun add(cursor: Long, messages: List<AcknowledgedMessage>) {
        val held = read()
        val kept = held.filter { it.seq <= cursor }
        if (messages.isNotEmpty() || kept.size < held.size) write(kept + messages)
    }

    fun told(cursor: Long, seq: Long) {
        write(upTo(cursor).map { if (it.seq == seq) it.copy(told = true) else it })
    }

    private fun read(): List<AcknowledgedMessage> {
        if (!any) return emptyList()
        files.rejectSymlinkFile(file)
        return JournalRecords.codec.decodeFromString(shape, Files.readString(file))
    }

    private fun write(messages: List<AcknowledgedMessage>) {
        val old = messages.filter { it.told }.dropLast(TOLD_KEPT).toSet()
        files.replace(file, JournalRecords.codec.encodeToString(shape, messages.filterNot { it in old }))
    }
}
