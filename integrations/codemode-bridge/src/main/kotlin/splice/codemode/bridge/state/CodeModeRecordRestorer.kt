// NEW: restored execution state is separate from immutable serialized record data.
package splice.codemode.bridge.state

import splice.codemode.bridge.CODE_MODE_LEGACY_METADATA_VERSION
import splice.codemode.bridge.CODE_MODE_METADATA_VERSION
import splice.codemode.bridge.CodeModeBaseline
import splice.codemode.bridge.CodeModeDispatch
import splice.codemode.bridge.CodeModeDispatchStage
import splice.codemode.bridge.CodeModeNativeContinuity
import splice.codemode.bridge.CodeModeOrigin
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeProgress
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.codemode.bridge.CodeModeRecordState

internal class CodeModeRecordRestorer {
    fun restore(saved: CodeModeRecordSnapshot): CodeModeRecord {
        val stale = stale(saved)
        val dispatch = recoveredDispatch(saved)
        val lost = lost(saved, dispatch)
        val phase = if (stale || lost) CodeModePhase.LOST else saved.phase
        val error = recoveryError(saved, stale, lost)
        val changed = phase != saved.phase || error != saved.error || dispatch != saved.dispatch
        val state = value(saved).copy(
            phase = phase,
            error = error,
            dispatch = dispatch,
            revision = if (changed) saved.revision + 1 else saved.revision,
        )
        return state.live().also { record ->
            record.live.retainedBytes = saved.retainedBytes
            CodeModeHeap.adopt(record, saved)
        }
    }

    private fun recoveryError(saved: CodeModeRecordSnapshot, stale: Boolean, lost: Boolean): String? = when {
        stale -> "code-mode replay metadata is unavailable; source was not rerun"
        lost ->
            "code-mode process state was lost after completed client calls: " +
                "${saved.results.keys}; source was not rerun"
        else -> saved.error
    }

    private fun recoveredDispatch(saved: CodeModeRecordSnapshot): CodeModeDispatch? {
        saved.dispatch?.let { return it.interrupted() }
        // Legacy STARTING is the typed failed-boot proof, even if its old dispatch bit is still set.
        return when {
            saved.phase == CodeModePhase.STARTING -> CodeModeDispatch(saved.id, CodeModeDispatchStage.PREPARED)
            saved.phase == CodeModePhase.LOST && saved.dispatchStarted ->
                CodeModeDispatch(saved.id, CodeModeDispatchStage.UNKNOWN)
            else -> null
        }
    }

    private fun stale(saved: CodeModeRecordSnapshot): Boolean =
        saved.phase != CodeModePhase.COMPLETED &&
            saved.metadataVersion !in CODE_MODE_LEGACY_METADATA_VERSION..CODE_MODE_METADATA_VERSION

    private fun lost(saved: CodeModeRecordSnapshot, dispatch: CodeModeDispatch?): Boolean = when (saved.phase) {
        CodeModePhase.COMPLETED -> false
        CodeModePhase.ACTIVE -> true
        CodeModePhase.STARTING ->
            dispatch?.stage != CodeModeDispatchStage.PREPARED || saved.sourceState?.itemComplete == false
        CodeModePhase.LOST -> saved.sourceState?.itemComplete == false
    }

    /** Storage adapters copy exact values; only process recovery applies loss semantics. */
    fun value(saved: CodeModeRecordSnapshot): CodeModeRecordState = CodeModeRecordState(
        id = saved.id,
        key = saved.key,
        phase = saved.phase,
        error = saved.error,
        revision = saved.revision,
        dispatch = saved.dispatch,
        accepted = CodeModeAccepted(saved.results.mapValues { (id, entry) -> entry.restore(id) }),
        issued = saved.issued,
        sessionId = saved.sessionId,
        conversationId = saved.conversationId,
        nativeBaseId = saved.nativeBaseId,
        postedOn = saved.postedOn,
        nativeCellId = saved.nativeCellId,
        nativeCompleted = saved.nativeCompleted,
        dispatchStarted = saved.dispatchStarted,
        nativeBatch = saved.nativeBatch,
        deliveredOnly = saved.deliveredOnly,
        replayAnchors = saved.replayAnchors,
        sourceState = saved.sourceState,
        origin = CodeModeOrigin(
            outer = saved.outer,
            outerCallId = saved.outerCallId,
            source = saved.source,
            baseline = CodeModeBaseline(
                inputCount = saved.baselineInputCount,
                inputDigest = saved.baselineInputDigest,
                logicalCount = saved.baselineLogicalCount,
                logicalDigest = saved.baselineLogicalDigest,
                metadataVersion = saved.metadataVersion,
            ),
        ),
        progress = CodeModeProgress(
            pending = saved.pending,
            nativeOutput = saved.nativeOutput,
            nativeNotifications = saved.nativeNotifications,
            output = saved.output,
            completionError = saved.completionError,
            totalCalls = saved.totalCalls,
            rounds = saved.rounds,
            updatedAt = saved.updatedAt,
            lastDigest = saved.lastDigest,
        ),
        carry = CodeModeNativeContinuity(
            saved.nativeSegments,
            saved.continuity,
            saved.continuityReplay,
            saved.nativeAfterExec,
        ),
    )
}

/** Immutable copies preserve every source, replay and continuity field under the same conversation lock. */
internal object CodeModeRecordSnapshots {
    fun of(record: CodeModeRecord): CodeModeRecordSnapshot = snapshot(record.state)

    private fun snapshot(record: CodeModeRecordState) = CodeModeRecordSnapshot(
        id = record.id,
        key = record.key,
        revision = record.revision,
        dispatch = record.dispatch,
        outer = record.origin.outer,
        outerCallId = record.origin.outerCallId,
        source = record.origin.source,
        phase = record.phase,
        pending = record.progress.pending,
        results = record.accepted.snapshot(),
        output = record.progress.output,
        error = record.error,
        totalCalls = record.progress.totalCalls,
        rounds = record.progress.rounds,
        updatedAt = record.progress.updatedAt,
        lastDigest = record.progress.lastDigest,
        baselineInputCount = record.origin.baseline.inputCount,
        baselineInputDigest = record.origin.baseline.inputDigest,
        metadataVersion = record.origin.baseline.metadataVersion,
        baselineLogicalCount = record.origin.baseline.logicalCount,
        baselineLogicalDigest = record.origin.baseline.logicalDigest,
        nativeSegments = record.carry.segments,
        continuity = record.carry.continuity,
        continuityReplay = record.carry.replay,
        completionError = record.progress.completionError,
        issued = record.issued,
        sessionId = record.sessionId,
        conversationId = record.conversationId,
        nativeBaseId = record.nativeBaseId,
        postedOn = record.postedOn,
        nativeCellId = record.nativeCellId,
        nativeCompleted = record.nativeCompleted,
        dispatchStarted = record.dispatchStarted,
        nativeBatch = record.nativeBatch,
        deliveredOnly = record.deliveredOnly,
        nativeOutput = record.progress.nativeOutput,
        nativeNotifications = record.progress.nativeNotifications,
        replayAnchors = record.replayAnchors,
        sourceState = record.sourceState,
        nativeAfterExec = record.carry.nativeAfterExec,
    )
}
