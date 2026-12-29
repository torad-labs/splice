// NEW: replay metadata validation is independent of history placement and canonical rewriting.
package splice.codemode.bridge.state

import splice.codemode.bridge.CODE_MODE_LEGACY_METADATA_VERSION
import splice.codemode.bridge.CODE_MODE_METADATA_VERSION
import splice.codemode.bridge.CodeModeRecord

/** A record's native and continuity items must sit inside the history and the continuity they are placed in. */
internal class CodeModeOffsets {
    fun problem(record: CodeModeRecord): String? = when {
        record.carry.segments.any { it.logicalOffset !in 0..record.origin.baseline.logicalCount } ->
            "code-mode replay metadata has an invalid native offset"
        record.carry.replay.any { it.logicalOffset !in 0..record.carry.continuity.size } ->
            "code-mode replay metadata has an invalid continuity offset"
        else -> null
    }
}

internal class CodeModeMetadataValidator {
    private val offsets = CodeModeOffsets()

    fun problem(record: CodeModeRecord): String? = when {
        record.origin.baseline.metadataVersion !in CODE_MODE_LEGACY_METADATA_VERSION..CODE_MODE_METADATA_VERSION ->
            "code-mode replay metadata is unavailable"
        record.origin.baseline.logicalCount < 0 -> "code-mode replay metadata has an invalid logical boundary"
        else -> offsets.problem(record) ?: legacyProblem(record)
    }

    private fun legacyProblem(record: CodeModeRecord): String? = when {
        record.origin.baseline.metadataVersion != CODE_MODE_LEGACY_METADATA_VERSION -> null
        record.origin.baseline.logicalDigest.isEmpty() -> "code-mode replay metadata has no logical digest"
        record.origin.baseline.inputDigest.isEmpty() -> "code-mode replay metadata has no wire digest"
        else -> null
    }
}
