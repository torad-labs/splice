// PORT-OF: codex-rs/tools/src/indirect_namespace_prefixes.rs @ rust-v0.179.0.
package splice.upstream.codemode

/** Namespace guidance is applied to fresh presentation data after ranking and schema preparation. */
public class CodeModeNamespacePrefixes(selectors: Selectors = Selectors(), registered: Registered = Registered()) {
    /** The catalog's three ways to name a namespace. Two that reach the same one must agree after trimming. */
    public data class Selectors(
        val namespaces: Map<String, String> = emptyMap(),
        val servers: Map<String, String> = emptyMap(),
        val builtin: Map<String, String> = emptyMap(),
    )

    /** What the turn offers: each MCP server with its namespaces, and the namespaces holding a built-in tool. */
    public data class Registered(
        val servers: List<Pair<String, String>> = emptyList(),
        val builtin: Set<String> = emptySet(),
    )

    private val prefixes: Map<String, String>

    /** A built-in selector annotates a namespace's header only: a flat listing has no header to carry it. */
    private val headers: Map<String, String>

    init {
        val resolved = selectors.namespaces.toSortedMap().mapValuesTo(LinkedHashMap()) { (name, prefix) ->
            CodeModeText.trim(prefix) to "namespaces.$name"
        }
        for ((server, namespace) in registered.servers) {
            val prefix = selectors.servers[server]?.let(CodeModeText::trim) ?: continue
            agree(resolved[namespace], prefix, namespace, "mcp_servers.$server")
            resolved.putIfAbsent(namespace, prefix to "mcp_servers.$server")
        }
        val builtin = LinkedHashMap<String, String>()
        for ((namespace, configured) in selectors.builtin.toSortedMap(CodeModeText.order)) {
            if (namespace !in registered.builtin) continue
            val prefix = CodeModeText.trim(configured)
            agree(resolved[namespace], prefix, namespace, "builtin_tool_namespaces.$namespace")
            if (namespace !in resolved && prefix.isNotEmpty()) builtin[namespace] = prefix
        }
        prefixes = resolved.mapValues { it.value.first }.filterValues { it.isNotEmpty() }
        headers = builtin
    }

    public fun codeMode(tools: List<CodeModeManual.NestedTool>): List<CodeModeManual.NestedTool> = tools.map { tool ->
        val prefix = prefixes[namespace(tool)] ?: return@map tool
        tool.copy(description = prepend(prefix, tool.description))
    }

    /** Plain and explicit members of one namespace share its header, so its description is read across all of them. */
    public fun prompt(tools: List<CodeModeManual.NestedTool>): List<CodeModeManual.NestedTool> {
        val descriptions = tools.filter { !CodeModeText.isBlank(it.metadata.namespaceDescription.orEmpty()) }
            .groupBy(::namespace) { it.metadata.namespaceDescription.orEmpty() }
        return tools.map { tool ->
            val namespace = namespace(tool)
            val prefix = prefixes[namespace] ?: headers[namespace] ?: return@map tool
            tool.copy(
                metadata = tool.metadata.copy(
                    namespace = namespace,
                    namespaceDescription = prepend(prefix, descriptions[namespace]?.first().orEmpty()),
                ),
            )
        }
    }

    private fun agree(prior: Pair<String, String>?, prefix: String, namespace: String, source: String) {
        require(prior == null || prior.first == prefix) {
            "Conflicting indirect description prefixes for namespace `$namespace`: `${prior?.second}` and `$source`"
        }
    }

    private fun namespace(tool: CodeModeManual.NestedTool): String =
        tool.metadata.namespace?.takeIf { it.isNotEmpty() } ?: CodeModeManual.DEFAULT_FUNCTION_NAMESPACE

    private fun prepend(prefix: String, description: String): String =
        if (description.isEmpty()) prefix else "$prefix\n\n$description"
}
