package splice.codemode.bridge.stream.batch

import kotlinx.serialization.json.JsonArray
import splice.codemode.bridge.CodeModeNativeContinuity
import splice.codemode.bridge.CodeModeNativeSegment
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeHistoryCodec
import splice.codemode.bridge.state.CodeModeAccepted

/** A transient aggregate lets existing callback folding own a whole serial response without duplicating its items. */
internal class CodeModeBatchViews(private val codec: CodexCodeModeHistoryCodec) {
    fun of(records: List<CodeModeRecord>): List<CodeModeRecord> {
        CodeModeBatchLinks.link(records)
        return records.mapNotNull { record ->
            when {
                !CodeModeBatchLinks.multiple(record) -> record
                CodeModeBatchHistory.owner(record).id != record.id -> null
                CodeModeBatchHistory.finished(record) != true -> null
                else -> view(record)
            }
        }
    }

    private fun view(owner: CodeModeRecord): CodeModeRecord {
        val members = owner.live.nativeBatchMembers
        val packet = checkNotNull(CodeModeBatchHistory.continuity(owner)) +
            checkNotNull(CodeModeBatchHistory.outputs(owner, codec))
        val projected = codec.projection.project(JsonArray(packet))
        val carry = CodeModeNativeContinuity(
            owner.carry.segments,
            projected.logicalItems,
            projected.replayItems.map { CodeModeNativeSegment(it.logicalOffset, it.items) },
        )
        val results = members.flatMap { it.accepted.snapshot().entries }.associate { (id, entry) ->
            id to entry.restore(id)
        }
        val state = owner.state
        val view = state.copy(
            carry = carry,
            accepted = CodeModeAccepted(results),
            issued = members.flatMap { it.issued },
            progress = state.progress.copy(
                pending = members.flatMap { it.progress.pending },
                nativeNotifications = members.flatMap { it.progress.nativeNotifications },
            ),
        ).live()
        view.live.nativeParent = owner.nativeParent
        view.live.nativeBatchOwner = owner
        view.live.nativeBatchMembers = members
        return view
    }
}
