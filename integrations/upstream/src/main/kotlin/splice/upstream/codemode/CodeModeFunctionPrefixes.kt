// PORT-OF: codex-rs/tools/src/functions_namespace_function_prefixes.rs @ rust-v0.179.0.
package splice.upstream.codemode

/** Trimmed prefixes affect available default-namespace tools before indexing or declaration rendering. */
public class CodeModeFunctionPrefixes(prefixes: Map<String, String>, available: List<CodeModeManual.NestedTool>) {
    private val prepared: Map<String, String> = LinkedHashMap<String, String>().apply {
        for (tool in available) {
            if (!defaultNamespace(tool) || tool.name in this) continue
            val prefix = prefixes[tool.name]?.let(CodeModeText::trim).orEmpty()
            if (prefix.isNotEmpty()) put(tool.name, prefix)
        }
    }

    /** A namespace spelled as the empty string keeps its original description. */
    public fun apply(tools: List<CodeModeManual.NestedTool>): List<CodeModeManual.NestedTool> = tools.map { tool ->
        val prefix = prepared[tool.name]?.takeIf {
            tool.metadata.namespace != "" && defaultNamespace(
                tool,
            ) && tool.codeModeName != CodeModeToolSearch.FUNCTION_NAME
        }
            ?: return@map tool
        tool.copy(description = if (tool.description.isEmpty()) prefix else "$prefix\n\n${tool.description}")
    }

    private fun defaultNamespace(tool: CodeModeManual.NestedTool): Boolean =
        tool.metadata.namespace == null || tool.metadata.namespace in setOf("", "functions")
}
