package splice.codemode.probes

import splice.codemode.bridge.diagnostics.CodeModeGatewayProbeSupport
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope

/** The metadata of an ordinary probe turn, scoped to the fixture's own conversation and session. */
internal class CodeModeGatewayProbeMeta(private val fixture: CodeModeGatewayProbeSupport) {
    fun turn(model: String): TurnMeta = TurnMeta(
        false,
        reasoning = TurnReasoning(ReasoningDisplay.OFF, "high", null, null),
        route = TurnRoute(true, model, model, 100),
        scope = TurnScope(conversationKey = fixture.key, sessionId = "session-${fixture.nonce}"),
    )
}
