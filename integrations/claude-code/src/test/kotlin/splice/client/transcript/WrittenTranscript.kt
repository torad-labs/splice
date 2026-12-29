// One session's transcript under a config folder, written and read back as the page shows it.
package splice.client.transcript

import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.session.transcript.TranscriptLookup
import splice.core.session.transcript.TranscriptMessage
import java.nio.file.Files
import java.nio.file.Path

internal class WrittenTranscript(private val home: Path, private val sessionId: String) {
    fun write(vararg lines: String) {
        val file = home.resolve("projects/-w-repo/$sessionId.jsonl")
        Files.createDirectories(file.parent)
        Files.writeString(file, lines.joinToString("\n", postfix = "\n"))
    }

    /** The messages of a transcript of exactly [lines]. */
    fun read(vararg lines: String): List<TranscriptMessage> {
        write(*lines)
        val found = TranscriptReader().page(sessionId, listOf(home), null, 100)
        assertTrue(found is TranscriptLookup.Found, found.toString())
        return (found as TranscriptLookup.Found).page.messages
    }
}
