// NEW: V4-36 redo (2026-09-17) — the doctor row for `system_prompt_mode = "replace"`. The operator
// amendment of 2026-09-15 binds this row to say the consequence plainly rather than let an operator
// discover it: replace substitutes the client's whole system field, and Claude Code ships its entire
// operating instruction set in that field.
package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.topology.TopologyLoader
import java.nio.file.Paths

class DoctorSystemPromptCheckTest {

    @Test
    fun `a replace-mode head says at INFO that Claude Code's instruction set is stripped`() {
        val row = promptRows(head("one", "\"stay terse\"", "\"replace\"")).single()
        assertEquals("system-prompt:one", row.name)
        assertEquals(CheckStatus.INFO, row.status)
        assertTrue(row.detail.contains("system_prompt_mode = \"replace\""), row.detail)
        assertTrue(row.detail.contains("entire operating instruction set"), row.detail)
        assertTrue(row.detail.contains("bare model with tools attached"), row.detail)
        assertTrue(requireNotNull(row.fix).contains("append"), row.fix.orEmpty())
    }

    /** V4-171: strip edits the client's field too, so it gets the same row — the repo ships no
     *  pattern list; the stance lives in this warning. */
    @Test
    fun `a strip-mode head says at INFO that the client field is edited and what is removed is the operator's`() {
        val row = promptRows(head("one", "\"^# Context management\"", "\"strip\"")).single()
        assertEquals("system-prompt:one", row.name)
        assertEquals(CheckStatus.INFO, row.status)
        assertTrue(row.detail.contains("system_prompt_mode = \"strip\""), row.detail)
        assertTrue(row.detail.contains("yours to own"), row.detail)
        // V4-172: NOT the replace remedy — "use append instead" would ship the regex list upstream
        // as prompt text.
        val fix = requireNotNull(row.fix)
        assertTrue(fix.contains("regexes, never prompt text"), fix)
        assertTrue(fix.contains("remove the layer"), fix)
    }

    /** V4-172: a mode that edits the client's field but names no text resolves to null and never
     *  reaches a seam. The row above fires only on a head that carries a prompt, so without this one
     *  the operator's belief that stripping happens is never contradicted. */
    @Test
    fun `strip mode with no pattern list warns that the client field is not edited at all`() {
        val row = promptRows(head("one", null, "\"strip\"")).single()

        assertEquals(CheckStatus.WARN, row.status)
        assertTrue(row.detail.contains("with no system_prompt or system_prompt_file"), row.detail)
        assertTrue(row.detail.contains("not edited at all"), row.detail)
    }

    @Test
    fun `a replace-mode head named by file warns too`() {
        val toml = head("one", null, "\"replace\"", file = "\"~/prompts/one.md\"")
        assertEquals(listOf("system-prompt:one"), promptRows(toml).map { it.name })
    }

    @Test
    fun `append mode is silent`() {
        assertEquals(emptyList<String>(), promptRows(head("one", "\"stay terse\"", "\"append\"")).map { it.name })
    }

    @Test
    fun `no declared mode is silent — append is the default`() {
        assertEquals(emptyList<String>(), promptRows(head("one", "\"stay terse\"", null)).map { it.name })
    }

    @Test
    fun `replace with no prompt is silent — nothing reaches the wire`() {
        assertEquals(emptyList<String>(), promptRows(head("one", null, "\"replace\"")).map { it.name })
    }

    @Test
    fun `only the replace head warns when two heads share a provider`() {
        val toml = head("one", "\"stay terse\"", "\"replace\"") +
            section("two", "\"stay terse\"", "\"append\"", port = 3902)
        assertEquals(listOf("system-prompt:one"), promptRows(toml).map { it.name })
    }

    /** The strip key edits the client's field like strip mode does, on the provider (gateway and its heads) or a head,
     *  so it gets the same disclosure wherever it is written, beside the head's own append. */
    @Test
    fun `a strip key on a provider or a head says at INFO that the client field is edited`() {
        val auth = "auth = { kind = \"api-key\", env = \"K\" }"
        val strip = "system_prompt_strip_file = \"gpt.strip\""
        val toml = head("one", "\"stay terse\"", null).replace(auth, "$auth\n$strip") +
            section("two", null, null, port = 3902) + "system_prompt_strip = \"^Do build original games\"\n"
        val rows = DoctorTestPorts.configChecks()
            .configurationChecks(DoctorTopology.Parsed(TopologyLoader.parse(toml)), Paths.get("/tmp/splice.toml"))
            .filter { it.name.startsWith("system-prompt") }

        val names = rows.map { it.name }
        assertEquals(listOf("system-prompt-strip:providers.cloud", "system-prompt-strip:heads.two"), names)
        assertTrue(rows.all { it.status == CheckStatus.INFO }, rows.toString())
        assertTrue(rows[0].detail.startsWith("provider 'cloud' sets system_prompt_strip"), rows[0].detail)
        assertTrue(rows[1].detail.contains("yours to own"), rows[1].detail)
    }

    /** Only the system-prompt rows: the section always also emits its topology summary. */
    private fun promptRows(toml: String) = DoctorTestPorts.configChecks()
        .configurationChecks(DoctorTopology.Parsed(TopologyLoader.parse(toml)), Paths.get("/tmp/splice.toml"))
        .filter { it.name.startsWith("system-prompt:") }

    /** One head on its own provider, the shape nearly every case needs. */
    private fun head(key: String, prompt: String?, mode: String?, file: String? = null): String =
        """
        [providers.cloud]
        dialect = "openai-chat"
        base_url = "https://openrouter.ai/api/v1"
        auth = { kind = "api-key", env = "K" }
        [[providers.cloud.models]]
        id = "m1"
        context_window = 8192

        """.trimIndent() + "\n" + section(key, prompt, mode, file)

    /** A head table alone, for a second head that shares the provider [head] already wrote. */
    private fun section(
        key: String,
        prompt: String?,
        mode: String?,
        file: String? = null,
        port: Int = 3901,
    ): String = buildString {
        append("[heads.$key]\n")
        append("provider = \"cloud\"\n")
        append("port = $port\n")
        append("discovery_prefix = \"claude-$key--\"\n")
        append("pinned_model = \"m1\"\n")
        if (prompt != null) append("system_prompt = $prompt\n")
        if (file != null) append("system_prompt_file = $file\n")
        if (mode != null) append("system_prompt_mode = $mode\n")
        append("\n")
    }
}
