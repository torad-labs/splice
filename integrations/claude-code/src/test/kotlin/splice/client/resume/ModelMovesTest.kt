// NEW: Oct 10, 2026 — a move that gives rows another model is recorded, so the Sessions page can draw where the
// session changed model; a move that gives none, and a rewrite that finds nothing to move, record nothing.
package splice.client.resume

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.resume.originals.TranscriptOriginals
import splice.core.session.transcript.ModelMove
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

class ModelMovesTest {
    private fun row(id: String, model: String, text: String) =
        """{"type":"assistant","message":{"id":"$id","model":"$model","content":[{"type":"text","text":"$text"}]}}"""

    private fun transcript(home: Path, vararg rows: String): Path {
        val file = home.resolve("projects/-w-repo/s1.jsonl")
        Files.createDirectories(file.parent)
        Files.writeString(file, rows.joinToString("\n", postfix = "\n"))
        return file
    }

    @Test
    fun `the move is recorded at its first moved message with the model and the command`(@TempDir home: Path) {
        val state = StatePaths(baseOverride = home.resolve("state"))
        val originals = TranscriptOriginals(state)
        val file = transcript(
            home,
            row("m0", "gpt-6.1", "already here"),
            row("m1", "claude-opus-5", "moved"),
            row("m2", "claude-opus-5", "moved too"),
        )
        val roster = CallingRoster("gpt-6.1", listOf("gpt-6.1"), "gpt")

        assertEquals(2, TranscriptModelRewrite(originals = originals).rewrite(file, roster))

        val moves = originals.moves.of("s1")
        assertEquals(1, moves.size)
        assertEquals(ModelMove("m1", "gpt-6.1", "gpt", moves.single().movedAt), moves.single())
        assertTrue(moves.single().movedAt > 0)
        // The rewrite changed the model, never the id the record points at.
        assertTrue(Files.readString(file).contains("\"id\":\"m1\""))
        assertTrue(Files.isRegularFile(state.modelMovesDir.resolve("s1.json")))
    }

    @Test
    fun `a rewrite with nothing to move records nothing, and a second move is added after the first`(
        @TempDir home: Path,
    ) {
        val originals = TranscriptOriginals(StatePaths(baseOverride = home.resolve("state")))
        val rewriter = TranscriptModelRewrite(originals = originals)
        val file = transcript(home, row("m1", "gpt-6.1", "here"))

        assertEquals(0, rewriter.rewrite(file, CallingRoster("gpt-6.1", listOf("gpt-6.1"), "gpt")))
        assertEquals(emptyList<ModelMove>(), originals.moves.of("s1"))

        Files.writeString(file, row("m1", "gpt-6.1", "here") + "\n" + row("m2", "kimi-k3", "there") + "\n")
        assertEquals(1, rewriter.rewrite(file, CallingRoster("gpt-6.1", listOf("gpt-6.1"), "gpt")))
        assertEquals(listOf("m2"), originals.moves.of("s1").map { it.messageId })
        Files.writeString(file, Files.readString(file) + row("m3", "kimi-k3", "there again") + "\n")
        assertEquals(1, rewriter.rewrite(file, CallingRoster("gpt-6.1", listOf("gpt-6.1"), "gpt")))
        assertEquals(listOf("m2", "m3"), originals.moves.of("s1").map { it.messageId })
    }

    @Test
    fun `Continue on completes the move its launch recorded, and is kept alone when the launch moved no row`(
        @TempDir home: Path,
    ) {
        val moves = ModelMoves(home)
        moves.record("s1", ModelMove("m1", "gpt-6-sol", "claudex", 2_000L, thinkingDropped = true))
        moves.moved("s1", ModelMove(null, "gpt-6-sol", "claudex", 1_000L, "claude-splice", "claude-fable-5-1"))
        assertEquals(
            listOf(ModelMove("m1", "gpt-6-sol", "claudex", 1_000L, "claude-splice", "claude-fable-5-1", true)),
            moves.of("s1"),
        )

        // a move between two commands that serve the model rewrote nothing: the handover is its only record
        moves.moved("s1", ModelMove(null, "gpt-6-sol", "codex", 3_000L, "claudex", "gpt-6-sol"))
        assertEquals(listOf("m1", null), moves.of("s1").map { it.messageId })
        assertEquals(listOf("claude-splice", "claudex"), moves.of("s1").map { it.fromCommand })
    }

    @Test
    fun `a move that did not come back drops the mark its launch wrote, and keeps the moves it made before`(
        @TempDir home: Path,
    ) {
        val moves = ModelMoves(home)
        // an earlier move that came back, then the failed attempt's launch rewrite
        moves.record("s1", ModelMove("m1", "claude-opus-5-5", "claude-splice", 1_000L))
        moves.moved("s1", ModelMove(null, "claude-opus-5-5", "claude-splice", 1_000L, "claudex", "gpt-6-sol"))
        moves.record("s1", ModelMove("m2", "gpt-5.6", "claudex", 3_000L))

        moves.unmoved("s1", "claudex", 2_000L)

        assertEquals(listOf("claude-opus-5-5"), moves.of("s1").map { it.model }, "it went on where it was")
        // a mark from before the attempt, or from another command, is not this move's to drop
        moves.unmoved("s1", "claude-splice", 2_000L)
        moves.unmoved("s1", "claudex", 2_000L)
        assertEquals(1, moves.of("s1").size)
        assertEquals(listOf(2_000L), moves.triedAt("s1"), "the attempt is kept once, when he pressed")
        assertEquals(emptyList<Long>(), moves.triedAt("s2"))
        assertEquals(emptyList<ModelMove>(), moves.of("s2\u0000"), "text no path can hold is no session")

        // of two marks that read the same, the last is the one the attempt wrote
        val twice = ModelMove("m3", "gpt-5.6", "claudex", 5_000L)
        val between = ModelMove("m4", "claude-opus-5-5", "claude-splice", 6_000L)
        listOf(twice, between, twice).forEach { moves.record("s3", it) }
        moves.unmoved("s3", "claudex", 4_000L)
        assertEquals(listOf(twice, between), moves.of("s3"))
    }

    @Test
    fun `another model on the same command is named by his pick, though its launch moved leftover rows elsewhere`(
        @TempDir home: Path,
    ) {
        val moves = ModelMoves(home)
        // the resume moved a leftover GPT row onto the newest Claude model the transcript used
        moves.record("s1", ModelMove("m1", "claude-fable-5-1", "claude-splice", 2_000L))
        // The launch happened between the press and arrival. Keep one mark, dated at the arrival.
        val picked = ModelMove(null, "claude-opus-5-5", "claude-splice", 3_000L, "claude-splice", "claude-fable-5-1")
        moves.moved("s1", picked, since = 1_000L)
        assertEquals(
            listOf(ModelMove("m1", "claude-opus-5-5", "claude-splice", 3_000L, "claude-splice", "claude-fable-5-1")),
            moves.of("s1"),
        )
    }
}
