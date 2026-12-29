package splice.head.turn

import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute

/** The metadata of a streaming turn on `model` whose reasoning is shown, for the tests of a live turn's readings. */
internal fun liveTurnMeta() = TurnMeta(
    compact = false,
    reasoning = TurnReasoning(
        showReasoning = ReasoningDisplay.TEXT,
        effort = "high",
        summary = "detailed",
        budgetTokens = null,
    ),
    route = TurnRoute(
        stream = true,
        originalModel = "model",
        upstreamModel = "model",
        clientMaxTokens = 100,
    ),
)
