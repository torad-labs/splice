package splice.desktop.steer

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat

@Serializable
internal data class PendingMessage(
    val message: ProjectMessage,
    val ticket: String? = null,
    val takenAt: Long = 0,
    val turn: String? = null,
) {
    fun receipt(now: Long): ProjectReceipt {
        val state = when {
            ticket == null -> "queued"
            now - takenAt >= RECEIPT_WAIT_MS -> "unknown"
            else -> "taken"
        }
        return ProjectReceipt(message.id, message.target, state)
    }
}

// Silence is not evidence of a miss. The same ticket can still establish entry after this point.
internal const val RECEIPT_WAIT_MS = 30_000L

@Serializable
internal data class ProjectStamp(val receipt: ProjectReceipt, val digest: String, val ticket: String?)

/**
 * The active queue is one atomic snapshot shared by a retiring daemon and its successor. A terminal stamp is
 * committed FIRST. If interrupted before the queue rewrite, the stamp still wins on every read. Settled IDs
 * neither expire into a replay window nor make the poller read the entire delivery history.
 */
internal class ProjectJournal(private val directory: Path) {
    private val pending = directory.resolve("pending.json")

    fun hasWork(): Boolean = !Files.notExists(pending, NOFOLLOW_LINKS)

    fun stamp(id: String): ProjectStamp? {
        val file = receiptFile(id)
        if (Files.notExists(file, NOFOLLOW_LINKS)) return null
        return read<ProjectStamp>(file).also {
            if (it.receipt.id != id) throw IOException("Project inbox receipt does not match its ID")
        }
    }

    fun finish(row: PendingMessage, delivery: String, card: CardState? = null): ProjectReceipt {
        val message = row.message
        val receipt = ProjectReceipt(message.id, message.target, delivery, card = card?.wire)
        val stamp = ProjectStamp(receipt, message.digest(), row.ticket)
        saveStamp(stamp)
        return receipt
    }

    /** The queue can discard the plaintext even on an explicit unknown. Its ticket still admits a late entry. */
    fun settle(ticket: String, id: String, delivery: SteerDelivery): Boolean {
        val stamp = stamp(id)?.takeIf { it.ticket == ticket } ?: return false
        if (stamp.receipt.delivery == "unknown" && delivery == SteerDelivery.ENTERED) {
            saveStamp(stamp.copy(receipt = stamp.receipt.copy(delivery = delivery.wire)))
        }
        return true
    }

    private fun saveStamp(stamp: ProjectStamp) {
        val file = receiptFile(stamp.receipt.id)
        SecureFile.writeAtomic0600(file, Json.encodeToString(stamp))
        force(file.parent)
        force(directory)
        force(directory.parent)
    }

    // SecureFile forces the contents before rename. A claim must also survive loss of the directory cache.
    private fun force(folder: Path) {
        FileChannel.open(folder, StandardOpenOption.READ).use { it.force(true) }
    }

    /** Steering and inbox admission share this lock. Never acquire it again inside edit. */
    inline fun <T> locked(block: () -> T): T {
        SecureFile.ownerOnlyDirectory(directory)?.let { throw IOException("Project inbox privacy: $it") }
        return TopologyFileLock.held(pending, block)
    }

    fun claimedLocked(id: String): Boolean =
        stamp(id) != null || (hasWork() && read<List<PendingMessage>>(pending).any { it.message.id == id })

    inline fun <T> edit(block: (MutableList<PendingMessage>) -> T): T =
        locked {
            val before = if (hasWork()) read<List<PendingMessage>>(pending) else emptyList()
            val rows = before.filterTo(mutableListOf()) { stamp(it.message.id) == null }
            val result = block(rows)
            if (rows != before) {
                SecureFile.writeAtomic0600(pending, Json.encodeToString(rows))
                force(directory)
                force(directory.parent)
            }
            result
        }

    private fun receiptFile(id: String): Path {
        val hash = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
        return directory.resolve("receipts").resolve(HexFormat.of().formatHex(hash))
    }

    private inline fun <reified T> read(path: Path): T {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("Invalid Project inbox record")
        return try {
            Json.decodeFromString<T>(Files.readString(path))
        } catch (failure: SerializationException) {
            // A decoder message can quote signed text. Keep it out of the HTTP response and logs.
            HandledFailures.recordTypeOnly("project_inbox.record", failure)
            throw IOException("Unreadable Project inbox record", failure)
        }
    }
}
