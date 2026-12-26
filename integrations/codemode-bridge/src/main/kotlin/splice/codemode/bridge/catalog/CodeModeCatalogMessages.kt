package splice.codemode.bridge.catalog

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.upstream.codemode.CodeModeFunctionPrefixes
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeNamespacePrefixes
import splice.upstream.codemode.CodeModePrefixBudget

/** Only the Code Mode families are selected from the model's sparse catalog messages. */
internal class CodeModeCatalogMessages(messages: JsonObject?) {
    private val tools = messages?.get("tools") as? JsonObject
    private val codeMode = tools?.get("code_mode") as? JsonObject
    private val indirect = tools?.get("indirect_description_prefixes") as? JsonObject
    private val functionPrefixes = strings(tools, "functions_namespace_functions_description_prefixes")
    private val selectors = CodeModeNamespacePrefixes.Selectors(
        namespaces = strings(indirect, "namespaces"),
        servers = strings(indirect, "mcp_servers"),
        builtin = strings(indirect, "builtin_tool_namespaces"),
    )
    val exec: CodeModeManual.Messages = CodeModeManual.Messages(
        execDescription = string(codeMode?.get("exec") as? JsonObject, "description"),
        deferredGuidance = string(codeMode, "deferred_nested_tools_guidance"),
        mcpPreamble = string(codeMode, "mcp_typescript_preamble"),
    )
    val waitDescription: String? = string(codeMode?.get("wait") as? JsonObject, "description")
    val waitParameters: String? = string(codeMode?.get("wait") as? JsonObject, "parameters")

    init {
        val limit = (tools?.get("description_prefix_budget_bytes") as? JsonPrimitive)?.takeIf { !it.isString }
        CodeModePrefixBudget(limit?.content?.toULongOrNull())
            .check(listOf(functionPrefixes, selectors.namespaces, selectors.builtin, selectors.servers))
    }

    fun functions(definitions: List<CodeModeManual.NestedTool>): List<CodeModeManual.NestedTool> =
        CodeModeFunctionPrefixes(functionPrefixes, definitions).apply(definitions)

    /** [available] is every tool the turn can call. Claude's own tools are the built-in ones, an MCP server's are not. */
    fun namespacePrefixes(available: List<CodeModeManual.NestedTool>): CodeModeNamespacePrefixes =
        CodeModeNamespacePrefixes(
            selectors,
            CodeModeNamespacePrefixes.Registered(
                builtin = available.filterNot { it.codeModeName.startsWith(MCP_TOOL_PREFIX) }.map { tool ->
                    tool.metadata.namespace?.takeIf(String::isNotEmpty) ?: CodeModeManual.DEFAULT_FUNCTION_NAMESPACE
                }.toSet(),
            ),
        )

    private fun strings(value: JsonObject?, key: String): Map<String, String> =
        (value?.get(key) as? JsonObject).orEmpty().mapNotNull { (name, text) ->
            (text as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { name to it }
        }.toMap()

    private fun string(value: JsonObject?, key: String): String? =
        (value?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** Claude names every MCP tool `mcp__<server>__<tool>`. */
internal const val MCP_TOOL_PREFIX = "mcp__"
