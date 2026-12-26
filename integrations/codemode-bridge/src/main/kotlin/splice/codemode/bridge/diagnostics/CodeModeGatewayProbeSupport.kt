package splice.codemode.bridge.diagnostics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CODE_MODE_METADATA_VERSION
import splice.codemode.bridge.CodeModeBaseline
import splice.codemode.bridge.CodeModeBody
import splice.codemode.bridge.CodeModeIssuedStep
import splice.codemode.bridge.CodeModeNativeContinuity
import splice.codemode.bridge.CodeModeNativeSegment
import splice.codemode.bridge.CodeModeOrigin
import splice.codemode.bridge.CodeModePending
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeProgress
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRecordState
import splice.codemode.bridge.CodeModeRoundLink
import splice.codemode.bridge.CodeModeRunContext
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.CodexCodeModeWire
import splice.codemode.bridge.history.CodeModeClientPrefix
import splice.codemode.bridge.state.CodeModeHistoryAnchor
import splice.codemode.bridge.state.CodeModeReplayAnchors
import splice.codemode.bridge.stream.CodeModeUpstreamPost
import splice.core.perf.InputDigest
import splice.core.perf.InputItemDigests
import splice.core.util.LogSink
import splice.upstream.InterceptedRoundPost
import splice.upstream.RoundBody
import splice.upstream.codemode.CodeModeResult
import java.nio.file.Path

internal class CodeModeGatewayProbeSupport(val nonce: String, directory: Path) {
    val json = Json { encodeDefaults = true }
    val location = CodeModeStateLocation(directory.resolve("records"), directory.resolve("legacy.json"))
    val logs = mutableListOf<String>()
    val log = LogSink { logs += it }
    val key = "parity-$nonce"
    val initial = listOf(user("begin-$nonce"))
    val native = listOf(
        buildJsonObject {
            put("type", "reasoning"); put("id", "rs-$nonce")
            put("summary", JsonArray(emptyList())); put("encrypted_content", "opaque-$nonce")
        },
        assistant("Same words. "),
        assistant("Same words."),
    )
    val nextClient = initial + assistant("Same words. Same words.") + user("next-$nonce")
    val baseline = initial + callback("old") + native.first() + user("continue-$nonce")

    fun user(text: String): JsonObject = message("user", text)
    fun assistant(text: String): JsonObject = message("assistant", text)
    private fun message(role: String, text: String): JsonObject = buildJsonObject {
        put("role", role); put("content", text)
    }
    fun callback(id: String): List<JsonElement> = listOf(
        buildJsonObject {
            put("type", "function_call"); put("call_id", id); put("name", "Read"); put("arguments", "{}")
        },
        buildJsonObject { put("type", "function_call_output"); put("call_id", id); put("output", "result-$nonce") },
    )
    fun body(items: List<JsonElement>): CodeModeBody = CodeModeBody(
        RoundBody.Tree(buildJsonObject { put("input", JsonArray(items)) }),
        json,
    )
    fun context(items: List<JsonElement>): CodeModeRunContext {
        val wire = CodexCodeModeWire(json, log)
        return CodeModeRunContext(
            CodexCodeModeBridge.Turn("probe-$nonce", key, "fixture-model", emptySet(), emptyList()),
            false,
            key,
            InputDigest.hex(JsonArray(items)),
            CodeModeRoundLink(
                CodeModeGatewayProbeSink,
                CodeModeUpstreamPost(
                    InterceptedRoundPost { error("history probe must not dispatch a model request") },
                    wire,
                ),
                body(items),
            ),
        )
    }
    fun record(): CodeModeRecord = CodeModeRecordState(
        id = "record-$nonce",
        key = key,
        phase = CodeModePhase.ACTIVE,
        origin = CodeModeOrigin(
            JsonObject(emptyMap()),
            "exec-$nonce",
            "source",
            CodeModeBaseline(1, "", 1, "", CODE_MODE_METADATA_VERSION),
        ),
        progress = CodeModeProgress(updatedAt = 1000, lastDigest = "request-$nonce"),
        carry = CodeModeNativeContinuity(
            listOf(CodeModeNativeSegment(1, listOf(native.first()))),
            emptyList(),
            emptyList(),
        ),
    ).live().also { record ->
        val anchors = CodeModeReplayAnchors(
            CodeModeHistoryAnchor(InputDigest.hex(initial.first()), 0),
            emptyMap(),
            client = CodeModeClientPrefix(baseline, InputItemDigests()).start(),
        )
        val calls = listOf("one", "two").map { id -> CodeModePending(id, id, "Read", JsonObject(emptyMap()), true) }
        val results = calls.associate { it.clientId to CodeModeResult(it.clientId, "result-$nonce") }
        record.update {
            copy(
                replayAnchors = anchors,
                issued = listOf(CodeModeIssuedStep("request-$nonce", calls)),
                progress = progress.copy(pending = calls),
                accepted = accepted.accepting(results, emptyMap()),
            )
        }
    }
    fun input(body: CodeModeBody?): JsonArray = checkNotNull(body?.request?.second) {
        "production history did not produce a Responses input"
    }
}
