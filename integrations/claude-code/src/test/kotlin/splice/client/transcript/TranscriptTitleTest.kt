// NEW: Oct 12, 2026 — a session with no registry name is called by its transcript title or work summary
// (custom-title, agent-name, ai-title, summary), falling back to the first line of the first real message its person sent.
package splice.client.transcript

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

private const val META = """{"type":"user","isMeta":true,"message":{"role":"user","content":"caveat nobody typed"}}"""
private const val RESULT =
    """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]}}"""

private fun person(text: String) = """{"type":"user","message":{"role":"user","content":${jsonString(text)}}}"""
private fun customTitle(text: String) = """{"type":"custom-title","customTitle":${jsonString(text)}}"""
private fun agentName(text: String) = """{"type":"agent-name","agentName":${jsonString(text)}}"""
private fun aiTitle(text: String) = """{"type":"ai-title","aiTitle":${jsonString(text)}}"""
private fun summary(text: String) = """{"type":"summary","summary":${jsonString(text)}}"""

private fun jsonString(text: String) = kotlinx.serialization.json.JsonPrimitive(text).toString()

class TranscriptTitleTest {
    @TempDir
    lateinit var tmp: Path

    private val fixture by lazy { ActivityTranscript(tmp) }

    private fun title(): String? = fixture.reader.title(ACTIVITY_ID, listOf(tmp))

    @Test
    fun `the title is the first line of the first message the person typed when no summary or custom title exists`() {
        fixture.write(listOf(META, person("fix the billing rounding\nit loses a cent on refunds"), person("later")))
        assertEquals("fix the billing rounding", title())
    }

    @Test
    fun `a note nobody typed and a tool result are not the first message`() {
        fixture.write(listOf(META, RESULT, person("  rename the users table  ")))
        assertEquals("rename the users table", title())
    }

    @Test
    fun `a long first line is cut to about eighty characters with an ellipsis`() {
        fixture.write(listOf(person("word ".repeat(40))))
        val cut = title().orEmpty()
        assertEquals(80, cut.length)
        assertEquals('…', cut.last())

        fixture.append(customTitle("a".repeat(78) + "\uD83D\uDE00x"))
        assertEquals("a".repeat(78) + "…", title(), "a character of two halves is never cut in half")
    }

    @Test
    fun `no message of the person's is no title, and one that arrives later is found`() {
        fixture.write(listOf(META, RESULT))
        assertNull(title())
        fixture.append(person("now there is one"))
        assertEquals("now there is one", title())
    }

    @Test
    fun `custom-title, agent-name, ai-title and summary beat the first user prompt in priority order`() {
        fixture.write(listOf(person("hello"), summary("Refactor session routing")))
        assertEquals("Refactor session routing", title())

        fixture.append(aiTitle("Session routing cleanup"))
        assertEquals("Session routing cleanup", title())

        fixture.append(agentName("docs-writer"))
        assertEquals("docs-writer", title())

        fixture.append(customTitle("OSS codebase cleanup & reorganization"))
        assertEquals("OSS codebase cleanup & reorganization", title())

        fixture.append(customTitle("atlas-new-voice"))
        assertEquals("atlas-new-voice", title())
    }

    @Test
    fun `custom-title in the tail of a large transcript is found without scanning the whole file`() {
        val filler = person("padding ".repeat(600))
        val lines = buildList {
            add(person("hello"))
            repeat(30) { add(filler) }
            add(customTitle("Console timeline polish"))
        }
        fixture.write(lines)
        assertEquals("Console timeline polish", title())
        assertTrue(fixture.bytes <= 70 * 1024, "tail read should stay bounded: read ${fixture.bytes} bytes")

        // The rename starts exactly at the tail's first byte, behind more than one tail of new rows.
        val rename = customTitle("Console timeline shipped")
        repeat(20) { fixture.append(filler) }
        fixture.append(rename)
        fixture.append(person("x".repeat((64 shl 10) - (rename + "\n" + person("") + "\n").length)))
        assertEquals("Console timeline shipped", title())
    }

    @Test
    fun `an unchanged poll reads zero bytes and a grown file reads only the newly appended tail`() {
        fixture.write(listOf(person("first ask")))
        assertEquals("first ask", title())
        val cold = fixture.bytes
        assertEquals("first ask", title())
        assertEquals(cold, fixture.bytes, "an unchanged poll reads zero bytes")

        val extra = person("second ask")
        fixture.append(extra)
        assertEquals("first ask", title())
        val deltaRead = fixture.bytes - cold
        assertTrue(deltaRead <= extra.toByteArray().size + 2, "grown file read only appended bytes ($deltaRead)")

        fixture.append(summary("Summarized work in progress"))
        assertEquals("Summarized work in progress", title())

        val rename = customTitle("Renamed while it was read")
        Files.writeString(fixture.file, rename.take(30), StandardOpenOption.APPEND)
        assertEquals("Summarized work in progress", title(), "half a row names nothing")
        fixture.append(rename.drop(30))
        assertEquals("Renamed while it was read", title(), "and is read again from its start when it is whole")
    }
}
