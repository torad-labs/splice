// NEW: V4-130 — TranscriptReader reads a session's transcript as a conversation, a page at a time.
// The fixture carries every record shape the reader has a rule for, in the order a real transcript
// writes them (one line per content block, several lines sharing one message.id), so each rule is
// asserted on the message list it produces, and the skipped counts are asserted EXACTLY: they are the
// page's denominator.
//
// WHERE: the root order (own head tree, vanilla, other heads' trees) is exercised through all three
// branches, including the other-heads fallback, which is the common case for the nine heads that keep
// their own tree, and a root whose projects dir is a symlink to the vanilla one.
package splice.client.transcript

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.transcript.TranscriptLookup
import splice.core.session.transcript.TranscriptMessage
import splice.core.session.transcript.TranscriptPage
import splice.core.session.transcript.TranscriptRole
import splice.core.session.transcript.TranscriptSource
import splice.core.session.transcript.TranscriptToolUse
import splice.core.util.HandledFailures
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

private const val ID = "3f2a9c1e-0000-4000-8000-000000000001"
private const val TS = "2026-09-18T10:00:00.000Z"
private const val TS_MS = 1_789_725_600_000L

/** An instant that parses, and whose milliseconds do not fit a Long. */
private const val FAR_TS = "+1000000000-12-31T23:59:59Z"

/** One record per line, in the order Claude Code writes them. */
private val FIXTURE = listOf(
    """{"type":"user","timestamp":"$TS","message":{"role":"user","content":"read the config"}}""",
    """{"type":"attachment","attachment":{"type":"file"}}""",
    """{"type":"assistant","timestamp":"$TS","message":{"id":"msg_1","role":"assistant","content":[""" +
        """{"type":"thinking","thinking":"private"}]}}""",
    """{"type":"assistant","timestamp":"$TS","message":{"id":"msg_1","role":"assistant","content":[""" +
        """{"type":"text","text":"Reading it now."}]}}""",
    """{"type":"assistant","timestamp":"$TS","message":{"id":"msg_1","role":"assistant","content":[""" +
        """{"type":"tool_use","id":"toolu_1","name":"Read","input":{"file_path":"/w/splice.toml"}}]}}""",
    """{"type":"user","timestamp":"$TS","message":{"role":"user","content":[""" +
        """{"type":"tool_result","tool_use_id":"toolu_1","content":"api_key = sk-abcdefghijklmnopqrstuvwxyz"}]}}""",
    """{this line is not json""",
    """{"type":"assistant","isSidechain":true,"message":{"id":"msg_side","role":"assistant","content":[""" +
        """{"type":"text","text":"subagent"}]}}""",
    """{"type":"system","subtype":"turn_duration","durationMs":12}""",
    """{"type":"user","isMeta":true,"message":{"role":"user","content":"<command-name>/model</command-name>"}}""",
    """{"type":"assistant","isApiErrorMessage":true,"message":{"id":"msg_err","role":"assistant","content":[""" +
        """{"type":"text","text":"overloaded_error"}]}}""",
    """{"type":"assistant","message":{"id":"msg_2","role":"assistant","content":[{"type":"text","text":"Done."}]}}""",
)

class TranscriptReaderTest {

    @TempDir
    lateinit var home: Path

    /** Writes the fixture as [root]/projects/<slug>/<ID>.jsonl and returns the file. */
    private fun transcript(root: Path, lines: List<String> = FIXTURE): Path {
        val file = root.resolve("projects/-w-repo/$ID.jsonl")
        Files.createDirectories(file.parent)
        Files.writeString(file, lines.joinToString("\n", postfix = "\n"))
        return file
    }

    private fun found(lookup: TranscriptLookup): TranscriptPage {
        assertTrue(lookup is TranscriptLookup.Found, lookup.toString())
        return (lookup as TranscriptLookup.Found).page
    }

    @Test
    fun `records fold into the conversation and everything else is counted by kind`() {
        val file = transcript(home.resolve(".claude"))
        val page = found(TranscriptReader().page(ID, listOf(home.resolve(".claude")), null, 100))
        assertEquals(file.toString(), page.path)
        assertEquals(
            listOf(
                TranscriptMessage(0, TranscriptRole.USER, TS_MS, "read the config"),
                TranscriptMessage(
                    1,
                    TranscriptRole.ASSISTANT,
                    TS_MS,
                    "Reading it now.",
                    messageId = "msg_1",
                    source = TranscriptSource(thinking = "private"),
                ),
                TranscriptMessage(
                    2,
                    TranscriptRole.ASSISTANT,
                    TS_MS,
                    """{"file_path":"/w/splice.toml"}""",
                    TranscriptToolUse("Read", false, "toolu_1"),
                    messageId = "msg_1",
                ),
                TranscriptMessage(
                    3,
                    TranscriptRole.TOOL,
                    TS_MS,
                    "api_key = [redacted]",
                    TranscriptToolUse("Read", true, "toolu_1"),
                ),
                TranscriptMessage(4, TranscriptRole.USER, null, "/model"),
                TranscriptMessage(5, TranscriptRole.SYSTEM, null, "API error: overloaded_error"),
                TranscriptMessage(6, TranscriptRole.ASSISTANT, null, "Done.", messageId = "msg_2"),
            ),
            page.messages,
        )
        assertEquals(
            mapOf("attachment" to 1, "sidechain" to 1, "system:turn_duration" to 1, "unparseable" to 1),
            page.skipped,
        )
        assertNull(page.next, "the whole file fit in one page")
    }

    @Test
    fun `an unparseable line is counted as skipped without a handled failure`() {
        transcript(home.resolve(".claude"))
        val before = HandledFailures.totalCount()

        val page = found(TranscriptReader().page(ID, listOf(home.resolve(".claude")), null, 100))

        assertEquals(1, page.skipped["unparseable"])
        assertEquals(before, HandledFailures.totalCount())
    }

    @Test
    fun `a malformed timestamp carries none without a handled failure`() {
        val root = home.resolve(".claude")
        transcript(
            root,
            listOf(
                """{"type":"user","timestamp":"not-a-timestamp","message":{"role":"user","content":"hello"}}""",
                """{"type":"user","timestamp":"$FAR_TS","message":{"role":"user","content":"far"}}""",
                """{"type":"attachment"}""",
            ),
        )
        val before = HandledFailures.totalCount()

        val page = found(TranscriptReader().page(ID, listOf(root), null, 100))

        val undated = listOf("hello", "far").mapIndexed { at, text ->
            TranscriptMessage(at.toLong(), TranscriptRole.USER, null, text)
        }
        assertEquals(undated, page.messages)
        assertEquals(before, HandledFailures.totalCount())
    }

    @Test
    fun `a seek ends between whole records, whatever their timestamps, without a handled failure`() {
        val root = home.resolve(".claude")
        transcript(
            root,
            listOf(
                """{broken""",
                """{"type":"user","timestamp":"bad","message":{"role":"user","content":"early"}}""",
                """{"type":"user","timestamp":"$FAR_TS","message":{"role":"user","content":"far"}}""",
                """{"type":"user","timestamp":"$TS","message":{"role":"user","content":"late"}}""",
            ),
        )
        val before = HandledFailures.totalCount()

        val page = found(TranscriptReader().pageAt(ID, listOf(root), TS_MS - 1, 100, null))

        assertEquals(listOf("early", "far"), page.messages.map { it.text })

        // One record longer than the stretch a seek walks: half of it is no place for a page to end.
        val long = "x ".repeat(150 shl 10)
        transcript(root, listOf("""{"type":"user","timestamp":"$TS","message":{"role":"user","content":"$long"}}"""))
        assertEquals(1, found(TranscriptReader().pageAt(ID, listOf(root), TS_MS + 1, 100, null)).messages.size)
        assertEquals(before, HandledFailures.totalCount())
    }

    @Test
    fun `a transcript read failure is still recorded as a handled failure`() {
        val root = home.resolve(".claude")
        transcript(root)
        val failing = TranscriptReader { _, _ -> throw java.io.IOException("synthetic read failure") }
        val before = HandledFailures.totalCount()

        assertNull(failing.title(ID, listOf(root), null))

        assertEquals(before + 1, HandledFailures.totalCount())
        assertEquals("transcript_reader.read_title", HandledFailures.recent().last().operation)
    }

    @Test
    fun `a slash command reads as the line the person typed, its output as a system line, a reminder never`() {
        val caveat = """{"type":"user","isMeta":true,"timestamp":"$TS","message":{"role":"user","content":""" +
            """"<local-command-caveat>The command below was run directly in Claude Code.</local-command-caveat>"}}"""
        val rename = """{"type":"user","timestamp":"$TS","message":{"role":"user","content":""" +
            """"<command-name>/rename</command-name>\n<command-message>rename</command-message>\n""" +
            """<command-args>notes-2-5</command-args>"}}"""
        val printed = """{"type":"user","timestamp":"$TS","message":{"role":"user","content":""" +
            """"<local-command-stdout>Session renamed to: notes-2-5</local-command-stdout>"}}"""
        val reminder = """{"type":"user","isMeta":true,"timestamp":"$TS","message":{"role":"user","content":[""" +
            """{"type":"text","text":"<system-reminder>\nCalled the Read tool\n</system-reminder>"}]}}"""
        val quiet = """{"type":"user","timestamp":"$TS","message":{"role":"user","content":""" +
            """"<local-command-stdout></local-command-stdout>"}}"""
        transcript(home.resolve(".claude"), listOf(caveat, rename, printed, reminder, quiet))
        val page = found(TranscriptReader().page(ID, listOf(home.resolve(".claude")), null, 100))
        assertEquals(
            listOf(
                TranscriptMessage(0, TranscriptRole.USER, TS_MS, "/rename notes-2-5"),
                TranscriptMessage(1, TranscriptRole.SYSTEM, TS_MS, "Session renamed to: notes-2-5"),
            ),
            page.messages,
        )
        assertEquals(mapOf("user:client-note" to 3), page.skipped, "the caveat is the client's note to the model")
    }

    @Test
    fun `a reply Claude Code wrote itself on resume is not shown, and its API errors still are`() {
        val said = """{"type":"user","message":{"role":"user","content":"hold silent"}}"""
        val synthetic = """{"type":"assistant","message":{"id":"msg_s","role":"assistant","model":"<synthetic>",""" +
            """"content":[{"type":"text","text":"No response requested."}]}}"""
        val error = """{"type":"assistant","isApiErrorMessage":true,"message":{"id":"msg_e","role":"assistant",""" +
            """"model":"<synthetic>","content":[{"type":"text","text":"API Error: Request rejected (429)"}]}}"""
        transcript(home.resolve(".claude"), listOf(said, synthetic, error))
        val page = found(TranscriptReader().page(ID, listOf(home.resolve(".claude")), null, 100))
        assertEquals(listOf("hold silent", "API Error: Request rejected (429)"), page.messages.map { it.text })
    }

    @Test
    fun `a reply Claude Code wrote itself stays hidden after an old move rewrote its synthetic mark`() {
        val said = """{"type":"user","message":{"role":"user","content":"hold silent"}}"""
        val rewritten = """{"type":"assistant","isApiErrorMessage":false,"message":{""" +
            """"id":"214d7588-8edc-43ce-b378-3aff5f2496f4","role":"assistant","model":"claude-fable-5-1",""" +
            """"stop_reason":"stop_sequence","stop_sequence":"","usage":{"input_tokens":0,"output_tokens":0},""" +
            """"content":[{"type":"text","text":"No response requested."}]}}"""
        // a real reply that used nothing still shows: its id is the API's
        val empty = """{"type":"assistant","message":{"id":"msg_0","role":"assistant","model":"claude-fable-5-1",""" +
            """"stop_sequence":"","usage":{"input_tokens":0,"output_tokens":0},""" +
            """"content":[{"type":"text","text":"ok"}]}}"""
        transcript(home.resolve(".claude"), listOf(said, rewritten, empty))
        val page = found(TranscriptReader().page(ID, listOf(home.resolve(".claude")), null, 100))
        assertEquals(listOf("hold silent", "ok"), page.messages.map { it.text })
    }

    @Test
    fun `pages continue where the last one stopped and never split a message`() {
        transcript(home.resolve(".claude"))
        val reader = TranscriptReader()
        val roots = listOf(home.resolve(".claude"))
        val first = found(reader.page(ID, roots, null, 2))
        // msg_1's three lines are one message group: its text AND its tool call land on this page.
        assertEquals(listOf(0L, 1L, 2L), first.messages.map { it.index })
        val second = found(reader.page(ID, roots, first.next, 2))
        assertEquals(listOf(3L, 4L), second.messages.map { it.index })
        val rest = generateSequence(second) { page -> page.next?.let { found(reader.page(ID, roots, it, 2)) } }.toList()
        assertEquals((0L..6L).toList(), (first.messages + rest.flatMap { it.messages }).map { it.index })
        assertEquals(4, rest.sumOf { it.skipped.values.sum() } + first.skipped.values.sum(), "each skip counted once")
    }

    @Test
    fun `tool ids survive forward pages newest pages and indexed response context`() {
        val root = home.resolve(".claude")
        val lines = listOf(
            """{"type":"assistant","message":{"id":"calls","content":[""" +
                """{"type":"tool_use","id":"first","name":"Read","input":{"file_path":"/synthetic/first"}},""" +
                """{"type":"tool_use","id":"second","name":"Read","input":{"file_path":"/synthetic/second"}}]}}""",
            """{"type":"user","message":{"content":[""" +
                """{"type":"tool_result","tool_use_id":"first","content":"first body"},""" +
                """{"type":"tool_result","tool_use_id":"second","content":"second body"}]}}""",
            """{"type":"assistant","message":{"id":"answer","content":[{"type":"text","text":"done"}]}}""",
        )
        transcript(root, lines)
        val reader = TranscriptReader()
        val roots = listOf(root)
        val first = found(reader.page(ID, roots, null, 1))
        assertEquals(listOf("first", "second"), first.messages.map { it.toolUse.id })
        val results = found(reader.page(ID, roots, first.next, 100)).messages
        assertEquals(listOf("first", "second"), results.filter { it.toolUse.result == true }.map { it.toolUse.id })
        assertTrue(
            results.filter { it.toolUse.result == true }.all { it.toolUse.name == null },
            "ids survive without a call on this page",
        )
        val whole = found(reader.page(ID, roots, null, 100)).messages
        val newest = found(reader.pageBefore(ID, roots, null, 100)).messages
        assertEquals(whole.map { it.toolUse.id }, newest.map { it.toolUse.id })
    }

    @Test
    fun `a head whose projects dir is a symlink to the vanilla tree finds the vanilla file`() {
        val vanilla = home.resolve(".claude")
        val file = transcript(vanilla)
        val linked = Files.createDirectories(home.resolve(".claude-linked"))
        Files.createSymbolicLink(linked.resolve("projects"), vanilla.resolve("projects"))
        val page = found(TranscriptReader().page(ID, listOf(linked, vanilla), null, 1))
        val named = linked.resolve("projects").resolve(file.parent.fileName).resolve(file.fileName)
        assertEquals(named.toString(), page.path)
    }

    @Test
    fun `a miss is missing, and a bad id or cursor is refused`() {
        val reader = TranscriptReader()
        val roots = listOf(home.resolve(".claude"), home.resolve(".claude-x"))
        assertEquals(TranscriptLookup.Missing, reader.page(ID, roots, null, 1))
        assertTrue(reader.page("../etc", roots, null, 1) is TranscriptLookup.Refused)
        assertTrue(reader.page(ID, roots, "1.2.3", 1) is TranscriptLookup.Refused)
        assertTrue(reader.page(ID, roots, "-1.0", 1) is TranscriptLookup.Refused)
    }

    /** The newest messages first, then each earlier page, as [TranscriptReader.pageBefore] hands them out. */
    private fun backwards(reader: TranscriptReader, roots: List<Path>, limit: Int): List<TranscriptPage> =
        generateSequence(found(reader.pageBefore(ID, roots, null, limit))) { page ->
            page.earlier?.let { found(reader.pageBefore(ID, roots, it, limit)) }
        }.toList()

    @Test
    fun `the newest messages come first as a page, and each earlier page continues from it`() {
        transcript(home.resolve(".claude"))
        val reader = TranscriptReader()
        val roots = listOf(home.resolve(".claude"))
        val forward = found(reader.page(ID, roots, null, 100)).messages.map { it.role to it.text }
        val pages = backwards(reader, roots, 3)
        // the newest page holds the newest three, oldest first inside it
        assertEquals(forward.takeLast(3), pages.first().messages.map { it.role to it.text })
        // stitched from the oldest page forward, the pages are the conversation once
        assertEquals(forward, pages.reversed().flatMap { it.messages }.map { it.role to it.text })
        // each page names the record it starts at: the slash command, then the reply's first line, then the origin
        val starts = listOf(9, 2).map { line -> FIXTURE.take(line).sumOf { it.toByteArray().size + 1 }.toString() }
        assertEquals(starts + null, pages.map { it.earlier })
    }

    @Test
    fun `an earlier page never splits a reply of several lines or a row of several results`() {
        transcript(home.resolve(".claude"))
        val reader = TranscriptReader()
        val roots = listOf(home.resolve(".claude"))
        // limit 5 would cut between msg_1's text and its call: the page takes the whole message instead
        val pages = backwards(reader, roots, 5)
        assertEquals(listOf(6, 1), pages.map { it.messages.size })
        val firstTwo = pages.first().messages.take(2).map { it.text }
        assertEquals(listOf("Reading it now.", """{"file_path":"/w/splice.toml"}"""), firstTwo)

        // two results of one row share one offset, which is all a cursor holds: a page takes both
        val row = """{"type":"user","message":{"role":"user","content":[""" +
            """{"type":"tool_result","tool_use_id":"a","content":"one"},""" +
            """{"type":"tool_result","tool_use_id":"b","content":"two"}]}}"""
        transcript(home.resolve(".claude"), listOf(row))
        val results = backwards(reader, roots, 1).map { page -> page.messages.map { it.text } }
        assertEquals(listOf(listOf("one", "two")), results)
    }

    @Test
    fun `message indices are unique and rise from the oldest page to the newest`() {
        transcript(home.resolve(".claude"))
        val pages = backwards(TranscriptReader(), listOf(home.resolve(".claude")), 2)
        val indices = pages.reversed().flatMap { it.messages }.map { it.index }
        assertEquals(indices.sorted(), indices)
        assertEquals(indices.size, indices.toSet().size)
    }

    @Test
    fun `a limit past the conversation returns all of it with nothing earlier, and a bad cursor is refused`() {
        transcript(home.resolve(".claude"))
        val reader = TranscriptReader()
        val roots = listOf(home.resolve(".claude"))
        val all = found(reader.pageBefore(ID, roots, null, 100))
        assertEquals(7, all.messages.size)
        assertNull(all.earlier)
        assertTrue(reader.pageBefore(ID, roots, "x", 3) is TranscriptLookup.Refused)
        val past = reader.pageBefore(ID, roots, "99999999", 3)
        assertTrue(past is TranscriptLookup.Refused, "past the end of the file")
    }

    @Test
    fun `an earlier page across a window boundary gives the same messages as reading the whole file`() {
        // 300 user lines of 1 KiB: the newest page has to read several 64 KiB windows back to find its 200.
        val pad = "x".repeat(1024)
        val lines = (0 until 300).map { n -> """{"type":"user","message":{"role":"user","content":"m$n $pad"}}""" }
        transcript(home.resolve(".claude"), lines)
        val reader = TranscriptReader()
        val roots = listOf(home.resolve(".claude"))
        val pages = backwards(reader, roots, 200)
        assertEquals(listOf(200, 100), pages.map { it.messages.size })
        val texts = pages.reversed().flatMap { it.messages }.map { it.text.substringBefore(' ') }
        assertEquals((0 until 300).map { "m$it" }, texts)

        // The file cut short under the read: nothing earlier can be read, so no block before the first is asked for.
        var opened = 0
        val cutShort = TranscriptReader { _, _ ->
            opened += 1
            InputStream.nullInputStream()
        }
        assertEquals(emptyList<TranscriptMessage>(), found(cutShort.pageBefore(ID, roots, null, 200)).messages)
        assertEquals(1, opened)
    }
}
