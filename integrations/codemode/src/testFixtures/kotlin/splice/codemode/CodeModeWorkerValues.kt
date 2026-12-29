// NEW: V4-156 — the code-mode worker protocol's value types and JSON codec.
package splice.codemode

import kotlinx.serialization.json.Json
import splice.upstream.codemode.CodeModeCall

internal object CodeModeJson {
    val codec: Json = Json { explicitNulls = true }
}

internal data class WorkerStart(
    val source: String,
    val tools: Set<String>,
    val descriptions: Map<String, String> = emptyMap(),
)

internal data class WorkerReply(
    val calls: List<CodeModeCall>?,
    val output: String?,
    val error: String?,
    val waitingForResults: Boolean = false,
)
