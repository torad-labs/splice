package splice.codemode.bridge.stream.source

import splice.codemode.bridge.CodeModeContinuity
import splice.codemode.bridge.CodeModeRecord
import splice.core.turn.GatewayCustomCall
import splice.core.turn.TurnOutcome

/** Commits executable source and its response membership before the source cursor is released. */
internal fun interface CodeModeItemSeal {
    fun seal(
        record: CodeModeRecord,
        call: GatewayCustomCall,
        continuity: CodeModeContinuity?,
        snapshot: TurnOutcome.Success?,
    ): Boolean
}
