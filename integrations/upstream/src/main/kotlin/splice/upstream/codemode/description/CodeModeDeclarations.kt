// PORT-OF: codex-rs/code-mode-protocol/src/description.rs @ rust-v0.179.0.
package splice.upstream.codemode.description

import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeText

/** The nested tools' part of exec's manual, each namespace's guidance above the first of its tools listed. */
internal class CodeModeDeclarations(private val descriptions: Map<String, String>) {
    /** Collection owns normalization; the listing preserves its supplied definitions. */
    fun all(tools: List<CodeModeManual.NestedTool>): List<String> = list(tools, Int.MAX_VALUE).sections

    /**
     * Beside direct tools the declarations and [types] share [maxBytes], and a note stands for the tools that do not
     * fit. With nothing listed the types say nothing, so they are left out too.
     */
    fun within(maxBytes: Int, types: List<String>, tools: List<CodeModeManual.NestedTool>): List<String> {
        val listing = list(tools, maxBytes - size(OMITTED_GUIDANCE) - types.sumOf(::size))
        val note = if (listing.omitted) listOf(OMITTED_GUIDANCE) else emptyList()
        return if (listing.sections.isEmpty()) note else note + types + listing.sections
    }

    private data class Listing(val sections: List<String>, val omitted: Boolean)

    private fun list(tools: List<CodeModeManual.NestedTool>, maxBytes: Int): Listing {
        val sections = ArrayList<String>()
        var remaining = maxBytes
        var omitted = false
        var namespace: String? = null
        for (tool in tools) {
            // A tool left out does not enter its namespace, so the next one that fits still carries the guidance.
            val entered = tool.metadata.namespace?.takeIf { it != namespace }
            val header = descriptions[entered]?.takeIf(String::isNotEmpty)?.let { "## $entered\n$it" }
            val declaration = listOfNotNull(header, declaration(tool))
            val bytes = declaration.sumOf(::size)
            if (bytes > remaining) {
                omitted = true
                continue
            }
            remaining -= bytes
            sections += declaration
            namespace = tool.metadata.namespace
        }
        return Listing(sections, omitted)
    }

    private fun declaration(tool: CodeModeManual.NestedTool): String {
        val global = CodeModeManual.identifier(tool.codeModeName)
        val heading = if (global == tool.codeModeName) "### `$global`" else "### `$global` (`${tool.codeModeName}`)"
        val sample = CodeModeText.trim(CodeModeSamples.render(tool))
        return if (sample.isEmpty()) heading else "$heading\n$sample"
    }

    /** Each section is charged its UTF-8 bytes and the blank line that joins it to the one before. */
    private fun size(section: String): Int = section.toByteArray(Charsets.UTF_8).size + SECTION_SEPARATOR_BYTES
}

private const val OMITTED_GUIDANCE =
    "Check `ALL_TOOLS` for the signatures and instructions of exec-only tools omitted here."

// why: Codex joins the manual's sections with "\n\n" and charges those 2 bytes to each.
private const val SECTION_SEPARATOR_BYTES = 2
