package splice.client.transcript

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.transcript.SessionHistoryRoot
import splice.core.session.transcript.SessionHistoryScan
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.Path

private const val BOTH = "3f2a9c1e-0000-4000-8000-000000000001"
private const val HISTORY_ONLY = "3f2a9c1e-0000-4000-8000-000000000002"
private const val TRANSCRIPT_ONLY = "3f2a9c1e-0000-4000-8000-000000000003"

/** One character, held as two halves. */
private const val SMILE = "\uD83D\uDE00"

class TranscriptHistoryIndexTest {
    @TempDir lateinit var home: Path

    @Test
    fun `history prompts and custom titles redact credential shapes before truncation`() {
        val plain = Files.createDirectories(home.resolve(".claude"))
        Files.writeString(
            plain.resolve("history.jsonl"),
            """{"sessionId":"$HISTORY_ONLY","display":"api_key=abcdefghijklmnopqrstuvwxyz123456",""" +
                """"project":"/work/atlas","timestamp":1}""" + "\n",
        )
        val project = Files.createDirectories(plain.resolve("projects/-work-atlas"))
        Files.writeString(
            project.resolve("$BOTH.jsonl"),
            """{"type":"custom-title","customTitle":"Bearer abcdefghijklmnopqrstuvwxyz123456"}""" + "\n",
        )
        val sessions = TranscriptHistoryIndex().scan(listOf(SessionHistoryRoot(null, plain))).sessions
        assertEquals("api_key=[redacted]", sessions.single { it.sessionId == HISTORY_ONLY }.name)
        assertEquals("Bearer [redacted]", sessions.single { it.sessionId == BOTH }.name)
        assertLongTextIsCutBetweenSecretsAndCharacters()
    }

    /** A message shows 65,536 characters. A token that crosses that place is masked whole, and neither a message nor a
     *  title ends in half of a character that takes two. */
    private fun assertLongTextIsCutBetweenSecretsAndCharacters() {
        fun shown(text: String): String = WrittenTranscript(home, BOTH)
            .read("""{"type":"user","message":{"role":"user","content":"$text"}}""").single().text
        val almost = "a".repeat(65_518)
        assertEquals("$almost[redacted jwt]", shown(almost + "eyJabcde.abcdefghij.abcdefghij"))
        val full = "a".repeat(65_535)
        assertEquals("$full\n… [cut: 2 more characters]", shown(full + SMILE))
        val title = "b".repeat(119)
        assertEquals(title, TranscriptMetadata.title(title + SMILE))
    }

    @Test
    fun `missing history and projects trees are expected absence, not handled failures`() {
        val plain = Files.createDirectories(home.resolve(".claude"))
        val before = HandledFailures.totalCount()

        val scan = TranscriptHistoryIndex().scan(listOf(SessionHistoryRoot(null, plain)))

        assertTrue(scan.sessions.isEmpty())
        assertTrue(scan.errors.isEmpty(), scan.errors.toString())
        assertEquals(before, HandledFailures.totalCount())
    }

    @Test
    fun `unparseable history and transcript lines leave no handled failure`() {
        val plain = Files.createDirectories(home.resolve(".claude"))
        Files.writeString(
            plain.resolve("history.jsonl"),
            """{not json""" + "\n" +
                """{"sessionId":"$BOTH","display":"First prompt","timestamp":1000}""" + "\n",
        )
        val project = Files.createDirectories(plain.resolve("projects/-work-atlas"))
        val transcript = project.resolve("$BOTH.jsonl")
        Files.writeString(
            transcript,
            """{"type":"custom-title","customTitle":"Atlas parser"}""" + "\n" +
                """{broken "cwd"}""" + "\n",
        )
        val before = HandledFailures.totalCount()

        val scan = TranscriptHistoryIndex().scan(listOf(SessionHistoryRoot(null, plain)))

        assertTrue(scan.errors.isEmpty(), scan.errors.toString())
        assertEquals("Atlas parser", scan.sessions.single { it.sessionId == BOTH }.name)
        assertEquals(before, HandledFailures.totalCount())
    }

    @Test
    fun `a projects source that cannot be listed is an error, not an empty tree`() {
        val plain = Files.createDirectories(home.resolve(".claude"))
        Files.writeString(plain.resolve("projects"), "not a directory")
        val scan = TranscriptHistoryIndex().scan(listOf(SessionHistoryRoot(null, plain)))
        assertTrue(scan.sessions.isEmpty())
        assertTrue(scan.errors.any { "projects" in it }, scan.errors.toString())
    }

    @Test
    fun `a title near the beginning or on the tail's first byte remains searchable in a large transcript`() {
        val plain = home.resolve(".claude")
        val project = Files.createDirectories(plain.resolve("projects/-work-atlas"))
        Files.writeString(
            project.resolve("$BOTH.jsonl"),
            """{"type":"custom-title","customTitle":"Atlas parser"}""" + "\n" +
                """{"type":"attachment","content":"${"x".repeat(70_000)}"}""" + "\n",
        )
        val title = """{"type":"custom-title","customTitle":"Atlas tail"}""" + "\n"
        fun attachment(chars: Int) = """{"type":"attachment","content":"${"x".repeat(chars)}"}""" + "\n"
        val rest = attachment((64 shl 10) - title.length - attachment(0).length)
        Files.writeString(project.resolve("$TRANSCRIPT_ONLY.jsonl"), attachment(140_000) + title + rest)
        val sessions = TranscriptHistoryIndex().scan(listOf(SessionHistoryRoot(null, plain))).sessions
        val names = sessions.associate { it.sessionId to it.name }
        assertEquals(mapOf(BOTH to "Atlas parser", TRANSCRIPT_ONLY to "Atlas tail"), names)
    }

    @Test
    fun `every history id and every primary transcript receives one explicit disposition`() {
        val plain = home.resolve(".claude")
        Files.createDirectories(plain)
        Files.writeString(
            plain.resolve("history.jsonl"),
            listOf(
                """{"sessionId":"$BOTH","display":"First prompt","project":"/work/atlas","timestamp":1000}""",
                """{"sessionId":"$BOTH","display":"Later prompt","project":"/work/atlas","timestamp":3000}""",
                """{"sessionId":"$HISTORY_ONLY","display":"No transcript yet",""" +
                    """"project":"/work/other","timestamp":2000}""",
                """{not json""",
                """{"display":"orphan without a session id"}""",
            ).joinToString("\n", postfix = "\n"),
        )
        val project = Files.createDirectories(plain.resolve("projects/-work-atlas"))
        Files.writeString(
            project.resolve("$BOTH.jsonl"),
            """{"type":"custom-title","customTitle":"Atlas parser","sessionId":"$BOTH"}""" + "\n" +
                """{"type":"user","cwd":"/work/atlas","sessionId":"$BOTH"}""" + "\n",
        )
        Files.createFile(project.resolve("$TRANSCRIPT_ONLY.jsonl"))
        Files.writeString(project.resolve("summary.log.jsonl"), "{}\n")
        val nested = Files.createDirectories(project.resolve("$BOTH/subagents"))
        Files.writeString(nested.resolve("agent-1.jsonl"), "{}\n")
        val outside = Files.createDirectories(home.resolve("outside-projects"))
        Files.createFile(outside.resolve("3f2a9c1e-0000-4000-8000-000000000004.jsonl"))
        Files.createSymbolicLink(plain.resolve("projects/-outside"), outside)
        val alias = Files.createDirectories(home.resolve(".claude-linked"))
        Files.createSymbolicLink(alias.resolve("projects"), plain.resolve("projects"))

        val scan = TranscriptHistoryIndex().scan(
            listOf(SessionHistoryRoot(null, plain), SessionHistoryRoot("linked", alias)),
        )
        assertEquals(setOf(BOTH, HISTORY_ONLY, TRANSCRIPT_ONLY), scan.sessions.map { it.sessionId }.toSet())
        assertEquals(3, scan.sessions.size, "repeated history rows and symlinked trees never duplicate a session")
        val both = scan.sessions.single { it.sessionId == BOTH }
        assertTrue(both.files.hasHistory && both.files.hasTranscript)
        assertEquals("Atlas parser", both.name, "the transcript's named title outranks its last prompt")
        assertEquals("/work/atlas", both.project)
        assertEquals(3000L, both.updatedAt, "the newest history entry wins even when its file is old")
        val historyOnly = scan.sessions.single { it.sessionId == HISTORY_ONLY }
        assertTrue(historyOnly.files.hasHistory)
        assertFalse(historyOnly.files.hasTranscript)
        assertEmptyTranscriptDisposition(scan)
        assertTrue(scan.errors.isEmpty(), scan.errors.toString())
    }

    private fun assertEmptyTranscriptDisposition(scan: SessionHistoryScan) {
        val empty = scan.sessions.single { it.sessionId == TRANSCRIPT_ONLY }
        assertFalse(empty.files.hasHistory)
        assertTrue(empty.files.hasTranscript, "an empty primary file still belongs to the source denominator")
    }
}
