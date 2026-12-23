package splice.codemode.probes

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.util.JsonScalars
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions

internal object CodeModeParityStarts {
    suspend fun execute(runtime: NativeCodeModeLifecycle, session: String, request: JsonObject): CodeModeParityStart {
        val definitions = (request["enabled_tools"] as? JsonArray).orEmpty().map { definition(it.jsonObject) }
        val options = NativeCodeModeOptions(
            CodeModeParityPayload.number(request, "yield_time_ms", PARITY_DEFAULT_OBSERVATION_BUDGET),
            CodeModeParityPayload.number(request, "max_output_tokens", PARITY_DEFAULT_OBSERVATION_BUDGET),
        )
        val cell = runtime.startNativeSession(
            session,
            JsonScalars.str(request, "source").orEmpty(),
            definitions,
            options,
        )
        return CodeModeParityStart(CodeModeParityCell(session, cell), options.yieldTimeMs)
    }

    private fun definition(item: JsonObject): CodeModeManual.NestedTool {
        val name = item.getValue("tool_name").jsonObject
        return CodeModeManual.NestedTool(
            name = JsonScalars.str(name, "name").orEmpty(),
            description = JsonScalars.str(item, "description").orEmpty(),
            inputSchema = item["input_schema"].takeUnless { it is JsonNull },
            outputSchema = item["output_schema"].takeUnless { it is JsonNull },
            metadata = CodeModeManual.Metadata(
                kind = when (val kind = JsonScalars.str(item, "kind")) {
                    "function" -> CodeModeManual.Kind.FUNCTION
                    "freeform" -> CodeModeManual.Kind.FREEFORM
                    else -> error("Unsupported fixture tool kind: $kind")
                },
                namespace = JsonScalars.str(name, "namespace"),
            ),
        )
    }
}

internal data class CodeModeParityStart(val held: CodeModeParityCell, val budget: Long)

// Match the pinned native host's default observation milliseconds and output-token request budget.
internal const val PARITY_DEFAULT_OBSERVATION_BUDGET = 10_000L
