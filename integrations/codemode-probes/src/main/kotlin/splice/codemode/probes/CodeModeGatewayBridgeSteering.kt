package splice.codemode.probes

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.diagnostics.CodeModeGatewayProbeSupport

internal class CodeModeGatewayBridgeSteering(private val fixture: CodeModeGatewayProbeSupport) {
    suspend fun run(): JsonObject {
        val observed = mutableMapOf<String, JsonElement>()
        for (kind in listOf("newUser", "editedOldResult", "rewind", "compaction")) {
            val directory = fixture.location.dir.parent.resolve(kind)
            val scoped = CodeModeGatewayProbeSupport(fixture.nonce, directory)
            observed[kind] = CodeModeGatewayBridgeSteeringCase(
                CodeModeGatewayBridgeProbeState(scoped, parallelCallbacks = false),
            ).run(kind)
        }
        observed["replayOwnership"] = CodeModeGatewayReplayOwnership(
            CodeModeGatewayProbeSupport(fixture.nonce, fixture.location.dir.parent.resolve("replayOwnership")),
        ).run()
        return JsonObject(observed)
    }
}
