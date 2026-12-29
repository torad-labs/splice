package splice.codemode.bridge

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CodeModeWireItems.item
import splice.codemode.bridge.CodeModeWireItems.output
import splice.codemode.bridge.CodeModeWireItems.read
import splice.core.turn.GatewayCustomCall
import splice.upstream.codemode.CodeModeResult

/** The parts of a finished script's record that a history suite builds by hand, for it to import by name. Mapped here
 *  so that a change to production's CodeModeRecordFactory cannot make a suite agree with itself. */
internal object CodeModeRecordFixtures {
    fun baseline(boundary: CodeModeInputBoundary) = CodeModeBaseline(
        inputCount = boundary.fullCount,
        inputDigest = boundary.fullDigest,
        logicalCount = boundary.logicalCount,
        logicalDigest = boundary.logicalDigest,
        metadataVersion = CODE_MODE_METADATA_VERSION,
    )

    /** [callbacks] client calls this script made, each answered. */
    fun CodeModeRecord.answered(callbacks: Int): CodeModeRecord = apply {
        repeat(callbacks) { at ->
            val clientId = "callback-$id-$at"
            update {
                val pendingCall = CodeModePending("runtime-$id-$at", clientId, "Read", JsonObject(emptyMap()), true)
                copy(progress = progress.copy(pending = progress.pending + pendingCall))
            }
            update {
                val supplied = mapOf(clientId to CodeModeResult(clientId, "synthetic result"))
                copy(accepted = accepted.accepting(supplied, emptyMap()))
            }
        }
    }

    /** The calls [answered] gave [record], as the client replays them. */
    fun callbacks(record: CodeModeRecord): List<JsonElement> = record.progress.pending.flatMap { call ->
        listOf(item(read(call.clientId)), item(output(call.clientId, "synthetic result")))
    }

    /** A completed script [outer] started at [boundary], which only its anchors verify: it holds no digests.
     *  [replay] is the reasoning GPT gave before the call. */
    fun completed(
        outer: GatewayCustomCall,
        boundary: CodeModeInputBoundary,
        replay: List<CodeModeNativeSegment>,
    ): CodeModeRecord = CodeModeRecordState(
        id = outer.callId,
        key = "key",
        phase = CodeModePhase.COMPLETED,
        origin = CodeModeOrigin(
            outer = outer.raw,
            outerCallId = outer.callId,
            source = outer.input,
            baseline = baseline(boundary).copy(inputDigest = "", logicalDigest = ""),
        ),
        progress = CodeModeProgress(output = "done", updatedAt = 1_000, lastDigest = "request"),
        carry = CodeModeNativeContinuity(
            segments = boundary.nativeSegments,
            continuity = emptyList(),
            replay = replay,
        ),
    ).live().also { it.update { copy(replayAnchors = boundary.replayAnchors) } }

    /** Gives [record] the Read [callback] it issued to the client and the "result" it accepted for it. */
    fun answer(record: CodeModeRecord, callback: String) {
        record.update {
            copy(accepted = accepted.accepting(mapOf(callback to CodeModeResult(callback, "result")), emptyMap()))
        }
        record.update {
            val nextIssued = CodeModeIssuedStep(
                "request",
                listOf(CodeModePending("runtime", callback, "Read", JsonObject(emptyMap()), true)),
            )
            copy(issued = issued + nextIssued)
        }
    }

    /** Reasoning [id] with an empty summary, as the client replays it. */
    fun reasoning(id: String): JsonElement =
        item("""{"type":"reasoning","id":"$id","summary":[],"encrypted_content":"e"}""")
}
