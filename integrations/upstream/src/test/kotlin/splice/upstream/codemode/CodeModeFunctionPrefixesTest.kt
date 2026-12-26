package splice.upstream.codemode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CodeModeFunctionPrefixesTest {
    @Test
    fun `an empty namespace specification keeps its original description`() {
        val tool = CodeModeManual.NestedTool(
            "alpha",
            "Tool alpha",
            null,
            metadata = CodeModeManual.Metadata(namespace = ""),
        )
        val prefixes = CodeModeFunctionPrefixes(mapOf("alpha" to "Guidance"), listOf(tool))
        assertEquals(listOf(tool), prefixes.apply(listOf(tool)))
    }

    /** Codex 0.179 dropped the 256-byte limit on this table alone; [CodeModePrefixBudget] covers every table. */
    @Test
    fun `a prefix longer than the retired function limit is applied whole`() {
        val tool = CodeModeManual.NestedTool("alpha", "Tool alpha", null)
        val guidance = "x".repeat(300)
        val prefixes = CodeModeFunctionPrefixes(mapOf("alpha" to " $guidance "), listOf(tool))
        assertEquals("$guidance\n\nTool alpha", prefixes.apply(listOf(tool)).single().description)
    }
}
