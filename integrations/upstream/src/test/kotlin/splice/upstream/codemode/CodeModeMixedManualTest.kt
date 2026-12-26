package splice.upstream.codemode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** exec's manual beside direct tools, as code-mode-protocol/src/description.rs @ rust-v0.179.0 writes it. */
class CodeModeMixedManualTest {
    private val note = "Check `ALL_TOOLS` for the signatures and instructions of exec-only tools omitted here."

    @Test
    fun `with no exec-only tool the manual ends at its guidance`() {
        val manual = mixed(emptyList())
        assertFalse(manual.contains("Shared MCP Types:"), manual)
        assertFalse(manual.contains(note), manual)
    }

    @Test
    fun `exec-only tools are declared under the shared types`() {
        val manual = mixed(listOf(tool("alpha", 10)))
        assertTrue(manual.indexOf("Shared MCP Types:") in 0 until manual.indexOf("### `alpha`"), manual)
        assertFalse(manual.contains(note), manual)
    }

    @Test
    fun `a tool too large for the allowance is replaced by a note and later ones still fit`() {
        val manual = mixed(listOf(tool("huge", 70_000, "Guidance."), tool("small", 10, "Guidance.")))
        assertFalse(manual.contains("### `docs__huge`"))
        assertTrue(manual.contains("$note\n\nShared MCP Types:"))
        assertTrue(manual.contains("## docs\nGuidance.\n\n### `docs__small`"))
    }

    @Test
    fun `with every tool omitted the note stands without the types`() {
        val manual = mixed(listOf(tool("huge", 70_000)))
        assertTrue(manual.endsWith("\n\n$note"))
        assertFalse(manual.contains("Shared MCP Types:"))
    }

    @Test
    fun `the allowance is charged in UTF-8 bytes and does not bound a code-mode-only manual`() {
        val wide = CodeModeManual.NestedTool("wide", "é".repeat(33_000), null)
        assertFalse(mixed(listOf(wide)).contains("### `wide`"))
        val only = CodeModeManual.description(listOf(wide), deferred = false)
        assertEquals(1, Regex("### `wide`").findAll(only).count())
    }

    private fun mixed(tools: List<CodeModeManual.NestedTool>): String =
        CodeModeManual.description(tools, false, CodeModeManual.DescriptionOptions(codeModeOnly = false))

    private fun tool(name: String, size: Int, guidance: String? = null) = CodeModeManual.NestedTool(
        name,
        "x".repeat(size),
        null,
        metadata = CodeModeManual.Metadata(namespace = guidance?.let { "docs" }, namespaceDescription = guidance),
    )
}
