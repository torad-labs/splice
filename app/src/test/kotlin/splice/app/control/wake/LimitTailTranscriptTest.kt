// The end of a conversation as it is read from the file the client writes: made-up lines in the clients' own shape,
// through the real reader, because what that reader leaves out decides whether a turn was over.
package splice.app.control.wake

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.transcript.TranscriptReader
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.http.TranscriptRoots
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

private const val LIMITED = "You've hit your limit · resets 3am (UTC)"

class LimitTailTranscriptTest {
    @TempDir
    lateinit var dir: Path

    private fun line(at: Int, type: String, message: String, more: String = ""): String =
        """{"type":"$type","isSidechain":false,$more"message":$message,"timestamp":"2026-03-10T20:00:0${at}Z"}"""

    private fun said(at: Int, text: String) =
        line(at, "assistant", """{"id":"msg_$at","model":"made-up","content":[{"type":"text","text":"$text"}]}""")

    private fun prompt(at: Int, text: String) = line(at, "user", """{"role":"user","content":"$text"}""")

    private fun called(at: Int) = line(
        at,
        "assistant",
        """{"id":"msg_$at","model":"made-up","content":[{"type":"tool_use","id":"t$at","name":"Bash","input":{}}]}""",
    )

    private fun result(at: Int, of: Int) = line(
        at,
        "user",
        """{"role":"user","content":[{"type":"tool_result","tool_use_id":"t$of","content":"built"}]}""",
    )

    private fun error(at: Int, text: String, model: String = "<synthetic>") = line(
        at,
        "assistant",
        """{"id":"msg_$at","model":"$model","content":[{"type":"text","text":"$text"}]}""",
        more = """"error":"rate_limit","isApiErrorMessage":true,""",
    )

    private fun end(vararg lines: String): ConversationEnd {
        val folder = Files.createDirectories(dir.resolve("claude/projects/made-up"))
        Files.writeString(folder.resolve("a.jsonl"), lines.joinToString("\n", postfix = "\n"))
        val config = ConfigService(StatePaths(baseOverride = dir), envReader = EnvReader { null }, log = LogSink {})
        val roots = TranscriptRoots(vanilla = dir.resolve("claude"))
        return requireNotNull(LimitTail(config, TranscriptReader(), roots, LogSink {}).read(WakeRig.session("a")))
    }

    private val notice = "<task-notification>the job ended</task-notification>"

    @Test
    fun `a job's notice after a finished answer does not make the limit cut its work`() {
        val end = end(prompt(1, "Build it"), said(2, "Done."), prompt(3, notice), error(4, LIMITED))
        val stop = requireNotNull(end.stop)
        assertFalse(stop.midWork)
        assertFalse(stop.asksPerson)
    }

    @Test
    fun `a question still waits for its person after a job's notice met the limit`() {
        val question = said(2, "Shall I delete the old one?")
        val stop = requireNotNull(end(prompt(1, "Build it"), question, prompt(3, notice), error(4, LIMITED)).stop)
        assertTrue(stop.asksPerson)
        assertFalse(stop.midWork)
        val answered = end(prompt(1, "Build it"), question, prompt(3, "yes"), error(4, LIMITED)).stop
        assertFalse(requireNotNull(answered).asksPerson)
    }

    @Test
    fun `a limit after a tool's result cut the turn in the middle of work`() {
        val stop = end(prompt(1, "Build it"), said(2, "On it."), called(3), result(4, of = 3), error(5, LIMITED)).stop
        assertTrue(requireNotNull(stop).midWork)
        assertEquals("made-up", stop.model)
    }

    @Test
    fun `an answer stamped later than an error after it has no time, one in the same moment has`() {
        val setBack = arrayOf(prompt(6, "Build it"), said(7, "On it."), error(2, LIMITED))
        assertNull(requireNotNull(end(*setBack).stop).answeredAtMs)
        assertNull(requireNotNull(end(*setBack, prompt(8, "go on"), error(9, LIMITED)).stop).answeredAtMs)
        val answer = said(2, "On it.").replace("msg_2", "msg_1")
        val stop = requireNotNull(end(prompt(1, "Build it"), answer, error(2, LIMITED)).stop)
        assertEquals(stop.atMs, stop.answeredAtMs)
    }

    @Test
    fun `a limit marked as an error names the model it was met on, in a session that never answered`() {
        val quota = "⚠ Individual quota reached. Please upgrade your subscription. Resets in 1h2m3s."
        val end = end(prompt(1, "Build it"), error(2, quota, model = "other"))
        val stop = requireNotNull(end.stop)
        assertEquals("other", stop.model)
        assertNull(stop.unknown)
        assertEquals(stop.atMs + 3_723_000L, stop.words.resetMs)
        assertEquals(MetLimit("other", stop.atMs, stop.words.resetMs), end.refused)
    }
}
