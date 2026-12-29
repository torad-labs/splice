package splice.codemode.probes.current

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeToolOutputs

/** How a probe reports one client result that the production bridge retained. */
internal class CodeModeGatewayRetainedResult {
    fun item(result: CodeModeResult): JsonObject = buildJsonObject {
        put("id", result.id); put("origin", result.origin.name)
        put("disposition", result.disposition.name); put("isError", result.isError)
        put("payload", checkNotNull(result.payload)); put("value", CodeModeToolOutputs.value(result))
    }
}
