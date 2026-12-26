package splice.codemode.bridge.catalog

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CODE_MODE_FIELD_INPUT
import splice.codemode.bridge.CODE_MODE_FIELD_TYPE
import splice.codemode.bridge.CodeModeOriginalImageModels
import splice.codemode.bridge.CodeModeToolPolicy
import splice.codemode.bridge.CodexCodeModeModels
import splice.codemode.bridge.CodexCodeModeSettings
import splice.codemode.bridge.FIELD_TOOLS
import splice.codemode.bridge.TYPE_ADDITIONAL_TOOLS
import splice.core.parse.AnthropicTurnBody
import splice.core.util.JsonScalars
import splice.dialect.responses.request.ResponsesDynamicToolChanges
import splice.upstream.BuiltTurn
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeToolDefinitions
import splice.upstream.codemode.CodeModeToolSearch
import splice.upstream.codemode.availability.CodeModeToolMode

/** One current tool catalog and its model facts are captured before starting an execution. */
internal class CodeModeTurnCatalogs(
    private val settings: CodexCodeModeSettings,
    private val originalImageModels: CodeModeOriginalImageModels,
) {
    fun definitions(
        body: AnthropicTurnBody,
        request: JsonObject,
        availability: ResponsesDynamicToolChanges.Availability = ResponsesDynamicToolChanges.availability(body.typed),
    ): List<CodeModeManual.NestedTool> {
        val additional = (request[CODE_MODE_FIELD_INPUT] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { JsonScalars.str(it, CODE_MODE_FIELD_TYPE) == TYPE_ADDITIONAL_TOOLS }
        val projected = CodeModeToolDefinitions.collect((additional?.get(FIELD_TOOLS) as? JsonArray).orEmpty())
        val initial = body.typed.tools.associateBy { it.name }
        val current = availability.currentCatalog.map { tool ->
            projected.firstOrNull { it.codeModeName == tool.name }
                ?.takeIf { initial[tool.name] == tool }
                ?: CodeModeManual.NestedTool(
                    tool.name,
                    tool.description.orEmpty(),
                    CodeModeToolDefinitions.parameters(tool.inputSchema ?: CodeModeToolDefinitions.emptyInputSchema),
                )
        }
        val search = projected.filter { it.codeModeName == CodeModeToolSearch.FUNCTION_NAME }
        return (current + search).map {
            it.copy(
                metadata = it.metadata.copy(
                    codeModeInputSchemaMaxBytes = settings.toolInputSchemaMaxBytes,
                ),
            )
        }
    }

    fun policy(
        body: AnthropicTurnBody,
        built: BuiltTurn,
        availability: ResponsesDynamicToolChanges.Availability = ResponsesDynamicToolChanges.availability(body.typed),
        toolMode: CodeModeToolMode = CodeModeToolMode.CODE_MODE_ONLY,
    ): CodeModeToolPolicy {
        val request = built.requestBody
        val input = (request[CODE_MODE_FIELD_INPUT] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val additional = input.firstOrNull { JsonScalars.str(it, CODE_MODE_FIELD_TYPE) == TYPE_ADDITIONAL_TOOLS }
        val eager = CodeModeToolDefinitions.collect((additional?.get(FIELD_TOOLS) as? JsonArray).orEmpty())
            .map { it.codeModeName }.toSet()
        val metadata = settings.modelCatalog.catalog().entries.firstOrNull { (name, _) ->
            CodexCodeModeModels.eligible(built.meta.route.upstreamModel, CodexCodeModeModels.normalize(listOf(name)))
        }?.value
        val supportsOriginal = metadata?.supportsOriginal ?: CodexCodeModeModels.eligible(
            built.meta.route.upstreamModel,
            CodexCodeModeModels.normalize(originalImageModels.ids()),
        )
        val unifiedImageBudget = settings.unifiedImageBudget && (metadata?.useResponsesLite == true || supportsOriginal)
        return CodeModeToolPolicy(
            deferredNames = availability.currentCatalog.map { it.name }.toSet() - eager,
            supportsOriginal = supportsOriginal,
            toolDescriptionFirst = settings.toolDescriptionFirst,
            showCellOverhead = settings.showCellOverhead,
            inputSchemaMaxBytes = settings.toolInputSchemaMaxBytes,
            presentation = CodeModePresentation(
                defaultExecYieldTimeMs = settings.defaultExecYieldTimeMs,
                modelMessages = metadata?.messages,
                imageDetailVisible = !unifiedImageBudget,
                toolMode = toolMode,
            ),
        )
    }
}
