// What the history refresh tests share: a history whose read lines are swapped for another session's, and a listing
// compared entry by entry.
package splice.client.transcript

import org.junit.jupiter.api.Assertions.assertEquals
import splice.core.session.transcript.SessionHistoryEntry
import splice.core.session.transcript.SessionHistoryScan
import java.nio.file.Files
import java.nio.file.Path

/** A row for a session Claude Code never wrote, padded with spaces before its brace to fill a line already read. */
private const val READ_AGAIN_ROW = """{"sessionId":"read-again"}"""

/** A history file a refresh has read. */
internal class ReadHistory(private val file: Path) {
    /** Overwrites each line with a row of the same length for a session Claude Code never wrote, keeping the file's
     *  newlines, its length and its stamp. A refresh has no reason to read these bytes again, and one that did would
     *  list that session. A line too short for the row, such as "{not json", is left as it was. */
    fun overwrite() {
        val stamp = Files.getLastModifiedTime(file)
        val lines = Files.readString(file).split('\n').map { line ->
            val room = line.encodeToByteArray().size - READ_AGAIN_ROW.length
            if (room < 0) line else READ_AGAIN_ROW.dropLast(1) + " ".repeat(room) + "}"
        }
        Files.writeString(file, lines.joinToString("\n"))
        Files.setLastModifiedTime(file, stamp)
    }
}

/** What a scan should list. */
internal class ExpectedSessions(private val expected: List<SessionHistoryEntry>) {
    /** Compares entry by entry, so a miss names the session and does not print both lists of sixty thousand. */
    fun assertListedBy(scan: SessionHistoryScan) {
        assertEquals(emptyList<String>(), scan.errors)
        assertEquals(expected.size, scan.sessions.size, "sessions listed")
        val wrong = expected.indices.firstOrNull { expected[it] != scan.sessions[it] }
        assertEquals(null, wrong?.let { "session $it: expected ${expected[it]}, listed ${scan.sessions[it]}" })
    }
}
