package splice.app.control.wake

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.transcript.KIND_INTERRUPTED
import splice.core.session.transcript.SentTexts
import splice.core.session.transcript.SessionTranscripts
import splice.core.session.transcript.TranscriptLookup
import splice.core.session.transcript.TranscriptMessage
import splice.core.session.transcript.TranscriptPage
import splice.core.session.transcript.TranscriptRole
import splice.core.session.transcript.TranscriptSource
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.http.TranscriptRoots
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Path

private const val LIMIT = "API error: You've hit your limit · resets 3am (UTC)"
private const val QUOTA = "⚠ Individual quota reached. Please upgrade your subscription. Resets in 1h2m3s."

class LimitTailTest {
    @TempDir
    lateinit var dir: Path

    private var reads = 0

    private fun said(vararg messages: Pair<TranscriptRole, String>): List<TranscriptMessage> =
        messages.mapIndexed { index, (role, text) ->
            val source = TranscriptSource(model = "made-up")
            TranscriptMessage(index.toLong(), role, 1_000L * (index + 1), text, source = source)
        }

    private fun end(messages: List<TranscriptMessage>, times: Int = 1): ConversationEnd? {
        val source = object : SessionTranscripts {
            override fun page(sessionId: String, roots: List<Path>, cursor: String?, limit: Int, cwd: String?) =
                TranscriptLookup.Found(TranscriptPage(sessionId, "test", messages, null, emptyMap())).also { reads++ }

            override fun pageBefore(sessionId: String, roots: List<Path>, before: String?, limit: Int, cwd: String?) =
                page(sessionId, roots, before, limit, cwd)

            override fun stamp(sessionId: String, roots: List<Path>, cwd: String?) = "unchanged"

            override fun sentTexts(sessionId: String, roots: List<Path>, ids: Set<String>) =
                SentTexts(null, emptyMap(), ids)
        }
        val config = ConfigService(StatePaths(baseOverride = dir), envReader = EnvReader { null }, log = LogSink {})
        val tail = LimitTail(config, source, TranscriptRoots(vanilla = dir))
        repeat(times - 1) { tail.read(WakeRig.session("a")) }
        return tail.read(WakeRig.session("a"))
    }

    @Test
    fun `a limit right after a tool ran cut the turn in the middle of work`() {
        val stop = end(
            said(
                TranscriptRole.USER to "Build it",
                TranscriptRole.TOOL to "ran the build",
                TranscriptRole.SYSTEM to LIMIT,
            ),
        )?.stop
        assertEquals(3_000L, stop?.atMs)
        assertTrue(requireNotNull(stop).midWork)
        assertFalse(stop.gemini)
    }

    @Test
    fun `a limit that met the prompt itself is not in the middle of work`() {
        val stop = end(
            said(
                TranscriptRole.ASSISTANT to "Done.",
                TranscriptRole.USER to "Now the next part",
                TranscriptRole.SYSTEM to LIMIT,
            ),
        )?.stop
        assertFalse(requireNotNull(stop).midWork)
        assertFalse(stop.asksPerson)
        assertEquals(1_000L, stop.answeredAtMs)
    }

    @Test
    fun `messages others send into the limit keep it one stop in the middle of work`() {
        val stop = end(
            said(
                TranscriptRole.TOOL to "ran the build",
                TranscriptRole.SYSTEM to LIMIT,
                TranscriptRole.PEER to "are you there",
                TranscriptRole.SYSTEM to LIMIT,
            ),
        )?.stop
        assertEquals(4_000L, stop?.atMs)
        assertTrue(requireNotNull(stop).midWork)
    }

    @Test
    fun `Gemini's limit is its model's own message`() {
        val end = end(said(TranscriptRole.TOOL to "ran the tests", TranscriptRole.ASSISTANT to QUOTA))
        val stop = requireNotNull(end?.stop)
        assertTrue(stop.gemini && stop.midWork)
        assertEquals("made-up", stop.model)
        assertEquals(2_000L + 3_723_000L, stop.words.resetMs)
        assertNull(end?.answered)
    }

    @Test
    fun `a question waits for its person when only programs wrote after it`() {
        fun asks(vararg after: Pair<TranscriptRole, String>) = end(
            said(
                TranscriptRole.ASSISTANT to "Shall I delete the old one?**",
                *after,
                TranscriptRole.SYSTEM to LIMIT,
            ),
        )?.stop?.asksPerson
        assertEquals(true, asks(TranscriptRole.PEER to "status"))
        assertEquals(true, asks(TranscriptRole.USER to "<task-notification>done</task-notification>"))
        assertEquals(true, asks(TranscriptRole.USER to "<system-reminder>a note</system-reminder>"))
        assertEquals(false, asks(TranscriptRole.USER to "yes, delete it"))
        assertEquals(false, asks(TranscriptRole.USER to "<system-reminder>a note</system-reminder>\nyes, delete it"))
    }

    @Test
    fun `a conversation that went on, was stopped by its person or met another error has no limit stop`() {
        val limited = said(TranscriptRole.USER to "Build it", TranscriptRole.SYSTEM to LIMIT)
        fun with(role: TranscriptRole, text: String, ts: Long?, kind: String? = null) =
            end(limited + TranscriptMessage(9, role, ts, text, source = TranscriptSource(kind = kind)))?.stop
        assertNull(with(TranscriptRole.ASSISTANT, "On it.", 9_000))
        assertNull(with(TranscriptRole.USER, "never mind", 9_000))
        assertNull(with(TranscriptRole.USER, "never mind", null))
        assertNull(with(TranscriptRole.SYSTEM, "stopped", 9_000, KIND_INTERRUPTED))
        assertNull(with(TranscriptRole.SYSTEM, "API error: the server had an error", 9_000))
        assertNotNull(with(TranscriptRole.USER, "Build it", 1_000), "the client writes the stopped prompt back")
        assertNotNull(with(TranscriptRole.SYSTEM, "continuing automatically", 9_000))
    }

    @Test
    fun `an unchanged conversation is read once`() {
        assertNotNull(end(said(TranscriptRole.SYSTEM to LIMIT), times = 5)?.stop)
        assertEquals(1, reads)
    }
}
