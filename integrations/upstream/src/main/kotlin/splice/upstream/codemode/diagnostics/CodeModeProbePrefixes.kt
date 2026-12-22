package splice.upstream.codemode.diagnostics

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.upstream.codemode.CodeModeFunctionPrefixes
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeNamespacePrefixes
import splice.upstream.codemode.CodeModePrefixBudget
import splice.upstream.codemode.CodeModeToolDefinitions

internal object CodeModeProbePrefixes {
    fun evaluate(input: JsonObject): JsonObject = try {
        val tools = CodeModeProbeTools.loadable(input["tools"])
        val configured = strings(input["function_prefixes"] as? JsonObject)
        val registered = (input["registered_namespaces"] as? JsonArray).orEmpty().map { value ->
            val pair = value as JsonObject
            checkNotNull(JsonScalars.str(pair, "server")) to checkNotNull(JsonScalars.str(pair, "namespace"))
        }
        val selectors = CodeModeNamespacePrefixes.Selectors(
            namespaces = strings(input["namespaces"] as? JsonObject),
            servers = strings(input["mcp_servers"] as? JsonObject),
            builtin = strings(input["builtin_tool_namespaces"] as? JsonObject),
        )
        CodeModePrefixBudget(CodeModeProbeTools.budget(input, "description_prefix_budget_bytes")?.toULong())
            .check(listOf(configured, selectors.namespaces, selectors.builtin, selectors.servers))
        val functions = CodeModeFunctionPrefixes(configured, tools).apply(tools)
        val builtin = (input["registered_builtin_namespaces"] as? JsonArray).orEmpty()
            .mapNotNull { JsonScalars.str(it) }.toSet()
        val prefixes = CodeModeNamespacePrefixes(
            selectors,
            CodeModeNamespacePrefixes.Registered(registered, builtin),
        )
        buildJsonObject {
            put("function_prepared", JsonArray(functions.map(CodeModeProbeTools::wire)))
            put(
                "runtime",
                JsonArray(prefixes.codeMode(CodeModeManual.prepare(functions)).map(CodeModeProbeTools::wire)),
            )
            put(
                "prompt_description",
                CodeModeManual.description(prefixes.prompt(CodeModeToolDefinitions.prompt(functions)), false),
            )
        }
    } catch (error: IllegalArgumentException) {
        buildJsonObject { put("error", error.message) }
    }

    private fun strings(input: JsonObject?): Map<String, String> = input.orEmpty().mapNotNull { (key, value) ->
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { key to it }
    }.toMap()
}
