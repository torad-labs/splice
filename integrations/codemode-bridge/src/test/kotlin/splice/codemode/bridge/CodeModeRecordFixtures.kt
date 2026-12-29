package splice.codemode.bridge

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CodeModeWireItems.item
import splice.codemode.bridge.CodeModeWireItems.output
import splice.codemode.bridge.CodeModeWireItems.read
import splice.upstream.codemode.CodeModeResult

/** The parts of a finished script's record that a history suite builds by hand, for it to import by name. */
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
}
