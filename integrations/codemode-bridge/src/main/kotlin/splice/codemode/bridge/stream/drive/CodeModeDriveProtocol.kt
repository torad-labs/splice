package splice.codemode.bridge.stream.drive

import splice.codemode.bridge.CodeModeBody
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeRunContext
import splice.core.turn.GatewayCustomCall
import splice.core.turn.TurnOutcome

/** One iteration's model input, outcome and optional admitted outer call. */
internal data class CodeModeDriveState(
    var body: CodeModeBody,
    var outcome: TurnOutcome,
    var suppliedOuter: GatewayCustomCall?,
)

/** Bounded outer-call admission. */
internal class CodeModeDriveProtocol(private val config: CodeModeBridgeConfig) {
    fun problem(
        context: CodeModeRunContext,
        calls: List<GatewayCustomCall>,
        outer: GatewayCustomCall?,
    ): String? {
        val hasTooManyCalls = calls.size > 1
        val isMissingOuter = outer == null && calls.isNotEmpty()
        if (hasTooManyCalls || isMissingOuter) return "code mode accepts one outer custom call per round"
        if (outer == null) return null
        return when {
            context.completed.any { it.origin.outerCallId == outer.callId } ->
                "duplicate completed code-mode call id '${outer.callId}'"
            config.bounds.maxRounds?.let { context.scripts >= it } == true -> "code-mode round limit exceeded"
            else -> null
        }
    }
}
