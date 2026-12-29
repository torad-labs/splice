package splice.codemode.bridge.surface

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CLIENT_SEARCH_TOOL
import splice.codemode.bridge.CODE_MODE_FIELD_INPUT
import splice.codemode.bridge.CODE_MODE_FIELD_TYPE
import splice.codemode.bridge.CODE_MODE_TOOL_NAME
import splice.codemode.bridge.CodeModeToolPolicy
import splice.codemode.bridge.FIELD_TOOLS
import splice.codemode.bridge.TYPE_ADDITIONAL_TOOLS
import splice.codemode.bridge.UnscriptedTools
import splice.codemode.bridge.catalog.CodeModeCatalogMessages
import splice.codemode.bridge.catalog.CodeModeWaitTool
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.dialect.responses.ResponsesFunctionNamespace
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeToolDefinitions
import splice.upstream.codemode.CodeModeToolSearch
import java.util.concurrent.ConcurrentHashMap

/** The declaration and reachable manual share one per-wire collision log. */
internal class CodeModeToolSurface(private val log: LogSink) {
    private val namespace = ResponsesFunctionNamespace()
    private val unscripted = UnscriptedTools()
    private val announcedCollisions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** V4-388: client functions live inside exec, including definitions added in source history. The ones GPT
     *  calls itself stay beside it ([UnscriptedTools]).
     *  [clientTools] is the initial catalog, keeping its historical manual stable. Later schemas
     *  stay documented at their own boundary, without becoming direct upstream function handlers.
     *  The provider captures current nested membership separately and retains native deferral. */
    fun injectTool(
        request: JsonObject,
        clientTools: Set<String>,
        policy: CodeModeToolPolicy = CodeModeToolPolicy(),
    ): JsonObject {
        val input = request[CODE_MODE_FIELD_INPUT] as? JsonArray ?: return request
        val leading = (input.firstOrNull() as? JsonObject)
            ?.takeIf { string(it, CODE_MODE_FIELD_TYPE) == TYPE_ADDITIONAL_TOOLS }
        val initial = leading ?: emptyInitialDeclaration()
        val tools = initial[FIELD_TOOLS] as? JsonArray
        require(tools != null) { "code mode requires a Responses lite additional_tools array" }
        val declared = surface(tools, CodeModeToolDefinitions.collect(tools), reachable(clientTools), policy)
        val rebuilt = buildList(input.size + 1) {
            add(JsonObject(initial + (FIELD_TOOLS to declared)))
            for (element in input.subList(if (leading == null) 0 else 1, input.size)) {
                val item = (element as? JsonObject)
                    ?.takeIf { string(it, CODE_MODE_FIELD_TYPE) == TYPE_ADDITIONAL_TOOLS }
                add(item?.let { historicalDeclaration(it, policy) } ?: element)
            }
        }
        return JsonObject(request + (CODE_MODE_FIELD_INPUT to JsonArray(rebuilt)))
    }

    private fun historicalDeclaration(item: JsonObject, policy: CodeModeToolPolicy): JsonObject {
        val tools = item[FIELD_TOOLS] as? JsonArray ?: return item
        // Adding a direct tool does not replace the script manual or repeat the exec and wait declarations.
        val members = namespace.members(tools)
        if (members.isNotEmpty() && members.all { unscripted.isDirect(string(it as? JsonObject, "name")) }) {
            return JsonObject(item + (FIELD_TOOLS to namespace.group(tools)))
        }
        val definitions = CodeModeToolDefinitions.collect(tools)
        val names = definitions.map { it.codeModeName }.toSet()
        return JsonObject(item + (FIELD_TOOLS to surface(tools, definitions, reachable(names), policy)))
    }

    /** What stands in for [tools], whose collected [definitions] the manual documents where [documented] names them. */
    private fun surface(
        tools: JsonArray,
        definitions: List<CodeModeManual.NestedTool>,
        documented: Set<String>,
        policy: CodeModeToolPolicy,
    ): JsonArray {
        val messages = CodeModeCatalogMessages(policy.modelMessages)
        val enabled = definitions.filter {
            it.codeModeName in documented || it.codeModeName == CodeModeToolSearch.FUNCTION_NAME
        }.map { CodeModeManual.withInputBudget(it, policy.inputSchemaMaxBytes) }
        val functions = messages.functions(enabled)
        val undeclared = (documented - enabled.map { it.codeModeName }.toSet())
            .map { CodeModeManual.NestedTool(it, "", null) }
        val nested = messages.namespacePrefixes(functions + undeclared).prompt(functions)
        // A client with a search of its own holds tools back, from the first request to the last.
        val deferred = CLIENT_SEARCH_TOOL in documented ||
            (documented - nested.map { it.codeModeName }.toSet()).isNotEmpty()
        val beside = namespace.members(tools).filter { tool ->
            val item = tool as? JsonObject
            unscripted.isDirect(string(item, "name")) ||
                string(item, CODE_MODE_FIELD_TYPE) !in setOf("function", "custom", "namespace", "tool_search")
        }
        val exec = execTool(
            CodeModeManual.description(
                nested,
                deferred,
                CodeModeManual.DescriptionOptions(
                    defaultYieldTimeMs = policy.defaultExecYieldTimeMs,
                    imageDetailVisible = policy.imageDetailVisible,
                    messages = messages.exec,
                ),
            ),
        )
        // Both native handlers stay advertised even when every client tool is deferred or withdrawn.
        return namespace.group(JsonArray(listOf(exec, CodeModeWaitTool.declaration(messages, log)) + beside))
    }

    private fun emptyInitialDeclaration(): JsonObject = buildJsonObject {
        put(CODE_MODE_FIELD_TYPE, TYPE_ADDITIONAL_TOOLS)
        put("role", "developer")
        put(FIELD_TOOLS, JsonArray(emptyList()))
    }

    /** The worker and manual use the same normalized identifiers and collision rule. */
    private fun reachable(clientTools: Set<String>): Set<String> {
        val scripted = unscripted.without(clientTools)
        val kept = CodeModeManual.nestedNames(scripted).toSet()
        (scripted - kept).filter { announcedCollisions.add(it) }.forEach { name ->
            val global = CodeModeManual.identifier(name)
            log("[code-mode] skipping client tool '$name': its code-mode name $global is taken")
        }
        return kept
    }

    /** codex-rs execute_spec.rs create_code_mode_tool: a freeform tool constrained by the exec grammar. */
    private fun execTool(description: String): JsonObject = buildJsonObject {
        put(CODE_MODE_FIELD_TYPE, "custom")
        put("name", CODE_MODE_TOOL_NAME)
        put("description", description)
        put(
            "format",
            buildJsonObject {
                put(CODE_MODE_FIELD_TYPE, "grammar")
                put("syntax", "lark")
                put("definition", CodeModeManual.GRAMMAR)
            },
        )
    }

    private fun string(item: JsonObject?, key: String): String = JsonScalars.str(item, key).orEmpty()
}
