package splice.codemode.probes.current

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CodeModeOnlyModels
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.CodexCodeModeTurnBuilder
import splice.codemode.bridge.diagnostics.CodeModeGatewayProbeSupport
import splice.codemode.probes.CodeModeGatewayProbeMeta
import splice.codemode.probes.CodeModeGatewaySearchTranscript
import splice.core.parse.AnthropicParse
import splice.core.util.JsonWire
import splice.dialect.responses.request.ResponsesToolResultMedia
import splice.provider.codex.CodexQuirks
import splice.upstream.BuiltTurn

/** Uses the actual Anthropic result parser and turn builder, with an explicitly bound tool catalog. */
internal class CodeModeGatewayScenarioRequests(
    private val fixture: CodeModeGatewayProbeSupport,
    private val specification: JsonObject,
) {
    private val model = "fixture-current-scenario-model"
    private val transcript = CodeModeGatewaySearchTranscript(fixture)

    fun prepare(manager: CodexCodeModeBridge, callbacks: List<JsonObject>, resumePrompt: String? = null): BuiltTurn {
        val resumed = resumePrompt?.let { listOf(fixture.user(it)) }.orEmpty()
        val client = transcript.client(callbacks) + resumed
        val body = AnthropicParse.parseAnthropicBody(
            JsonWire.string(
                buildJsonObject {
                    put("model", model); put("max_tokens", 100)
                    put("tools", specification.getValue("tools")); put("messages", JsonArray(client))
                },
            ),
        )
        val builder = CodexCodeModeTurnBuilder(
            manager,
            ResponsesToolResultMedia(CodexQuirks().defaultQuirks()),
            codeModeOnly = CodeModeOnlyModels { listOf(model) },
        )
        val results = builder.toolResults(body).associateBy { it.id }
        return builder.prepare(
            body,
            "session-${fixture.nonce}",
            BuiltTurn(
                buildJsonObject {
                    put("input", JsonArray(declarations() + transcript.input(callbacks, results) + resumed))
                },
                CodeModeGatewayProbeMeta(fixture).turn(model),
            ),
        )
    }

    private fun declarations(): List<JsonObject> = listOf(
        buildJsonObject {
            put("type", "additional_tools"); put("role", "developer")
            put("tools", specification.getValue("declarations"))
        },
        buildJsonObject { put("role", "developer"); put("content", "") },
    )
}
