// NEW: Oct 19, 2026 (docs/specs/peer-messaging.md 2): the cursors beside a peer's journal. read.cursor is the
// last seq the reader acknowledged, written by the daemon; webhook.cursor is the last seq the webhook finished,
// written by the helper; codex.cursor (Oct 27, 2026) is the last message a codex peer's helper finished handing to its
// thread. Each file holds one decimal number.
package splice.sessions.peer.journal

import splice.core.util.HandledFailures
import splice.storage.io.TopologyFileLock
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

private const val PEER_READ_CURSOR_FILE = "read.cursor"
private const val PEER_WEBHOOK_CURSOR_FILE = "webhook.cursor"
private const val PEER_CODEX_CURSOR_FILE = "codex.cursor"

internal class JournalCursors(dir: Path, private val files: PeerJournalFiles) {
    private val readFile: Path = dir.resolve(PEER_READ_CURSOR_FILE)
    private val webhookFile: Path = dir.resolve(PEER_WEBHOOK_CURSOR_FILE)
    private val codexFile: Path = dir.resolve(PEER_CODEX_CURSOR_FILE)
    private val acknowledged = AcknowledgedMessages(dir, files)

    /** The seq of the last message a codex peer finished handing to its thread; null when the file is not there or
     *  holds no number, and the journal's hand-over records then say how far it got. */
    fun codex(): Long? = numberIn(codexFile)

    fun advanceCodex(to: Long) {
        files.writeNumber(codexFile, to)
    }

    /** A Codex consumer with no place of its own inherits acknowledged mail once; later acknowledgments cannot skip its
     *  pending work. */
    fun inheritReadForCodex() {
        if (codex() == null) advanceCodex(read())
    }

    /** The last seq the reader acknowledged, or 0. */
    fun read(): Long = numberIn(readFile) ?: 0L

    /** Moves the read cursor up to [to], and never back; the part it moved past, which ends where the cursor then
     *  stands. Two requests can acknowledge at once, and so can two daemons while one hands over to the next, so the
     *  read, the compare and the write are one step under a lock they all take. Those of [messages] that this move
     *  passes are kept as acknowledged. */
    fun advanceRead(to: Long, messages: List<AcknowledgedMessage> = emptyList()): AcknowledgedRange {
        val before = read()
        if (to <= before) return AcknowledgedRange(before, before)
        files.prepare()
        return TopologyFileLock.held(readFile) {
            val held = read()
            if (to > held) {
                acknowledged.add(held, messages.filter { it.seq > held })
                files.writeNumber(readFile, to)
            }
            AcknowledgedRange(held, maxOf(held, to))
        }
    }

    /** The messages kept as acknowledged, in seq order. */
    fun acknowledged(): List<AcknowledgedMessage> =
        if (acknowledged.any) TopologyFileLock.held(readFile) { acknowledged.upTo(read()) } else emptyList()

    /** Keeps that the writer of the acknowledged message [seq] needs no more word of it. */
    fun told(seq: Long) {
        TopologyFileLock.held(readFile) { acknowledged.told(read(), seq) }
    }

    /** The last seq the webhook finished, or null when it never pushed or its cursor was reset. */
    fun webhook(): Long? = numberIn(webhookFile)

    fun advanceWebhook(to: Long) {
        files.writeNumber(webhookFile, to)
    }

    /** Forgets the webhook's place; true when there was one. */
    fun resetWebhook(): Boolean = Files.deleteIfExists(webhookFile)

    private fun numberIn(file: Path): Long? {
        if (!Files.exists(file)) return null
        return try {
            Files.readString(file).trim().toLongOrNull()
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("journal_cursors.read", failure)
            null
        }
    }
}
