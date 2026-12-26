package splice.upstream.codemode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The rules of codex-rs tools/src/indirect_namespace_prefixes.rs @ rust-v0.179.0. */
class CodeModeNamespacePrefixesTest {
    private val plain = CodeModeManual.NestedTool("alpha", "Tool alpha", null)
    private val explicit = CodeModeManual.NestedTool(
        "beta",
        "Tool beta",
        null,
        metadata = CodeModeManual.Metadata(namespace = "functions", namespaceDescription = "Shared."),
    )

    @Test
    fun `a built-in selector annotates the header once and leaves the flat listing alone`() {
        val prefixes = prefixes(builtin = " Own tools. ", registered = setOf("functions"))
        val manual = CodeModeManual.description(prefixes.prompt(listOf(plain, explicit)), deferred = false)
        assertTrue(manual.contains("## functions\nOwn tools.\n\nShared.\n\n### `alpha`"), manual)
        assertEquals(1, Regex("Own tools\\.").findAll(manual).count(), manual)
        assertEquals(listOf(plain, explicit), prefixes.codeMode(listOf(plain, explicit)))
    }

    @Test
    fun `a built-in selector is ignored where the namespace holds no built-in tool`() {
        val prefixes = prefixes(builtin = "Own tools.", registered = setOf("other"))
        assertEquals(listOf(plain), prefixes.prompt(listOf(plain)))
    }

    @Test
    fun `a namespace selector that agrees with the built-in one also annotates the flat listing`() {
        val prefixes = prefixes(namespace = "Same.", builtin = " Same. ", registered = setOf("functions"))
        assertEquals("Same.\n\nTool alpha", prefixes.codeMode(listOf(plain)).single().description)
    }

    @Test
    fun `selectors that disagree are refused even when one of them is empty`() {
        for (namespace in listOf("Different.", "")) {
            val refused = assertThrows(IllegalArgumentException::class.java) {
                prefixes(namespace = namespace, builtin = "Own.", registered = setOf("functions"))
            }
            assertEquals(
                "Conflicting indirect description prefixes for namespace `functions`: " +
                    "`namespaces.functions` and `builtin_tool_namespaces.functions`",
                refused.message,
            )
        }
        val unregistered = prefixes(namespace = "Different.", builtin = "Own.", registered = emptySet())
        val manual = CodeModeManual.description(unregistered.prompt(listOf(plain)), deferred = false)
        assertTrue(manual.contains("## functions\nDifferent.\n\n"), manual)
        assertFalse(manual.contains("Own."), manual)
    }

    private fun prefixes(builtin: String, registered: Set<String>, namespace: String? = null) =
        CodeModeNamespacePrefixes(
            CodeModeNamespacePrefixes.Selectors(
                namespaces = listOfNotNull(namespace?.let { "functions" to it }).toMap(),
                builtin = mapOf("functions" to builtin),
            ),
            CodeModeNamespacePrefixes.Registered(builtin = registered),
        )
}
