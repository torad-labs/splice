// NEW: aggregates billed upstream outcomes across hidden code-mode continuation rounds.
package splice.codemode.bridge.stream

import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.history.CodeModeContinuityCapture
import splice.core.turn.NativeDeliverySnapshot
import splice.core.turn.ResponseShape
import splice.core.turn.RoundText
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.util.JsonScalars

internal class CodeModeOutcomeAccumulator {
    private var success: TurnOutcome.Success? = null

    fun absorb(value: TurnOutcome.Success) {
        success = mergeSuccess(success, value.copy(handoffs = value.handoffs.copy(customCalls = emptyList())))
    }

    fun finish(outcome: TurnOutcome): TurnOutcome {
        val prior = success ?: return outcome
        return when (outcome) {
            is TurnOutcome.Success -> mergeSuccess(prior, outcome)
            is TurnOutcome.Failure -> {
                val usage = prior.usage.followedBy(terminalUsage(outcome))
                val partial = outcome.partial?.takeUnless { outcome.cause.permanent }
                outcome.copy(
                    partial = partial?.let { mergePartial(prior, it, usage) },
                    salvagedUsage = usage,
                )
            }
            is TurnOutcome.ClientAbandoned -> outcome.copy(
                salvagedUsage = prior.usage.followedBy(outcome.salvagedUsage),
            )
        }
    }

    // Suppress the source re-anchor, but keep the request ownership declared by the ending's producer.
    fun finishLocal(outcome: TurnOutcome): TurnOutcome = when (outcome) {
        is TurnOutcome.Success -> mergeSuccess(success, outcome)
        is TurnOutcome.Failure -> outcome.copy(partial = null, salvagedUsage = accumulatedUsage(outcome.salvagedUsage))
        is TurnOutcome.ClientAbandoned -> outcome.copy(salvagedUsage = accumulatedUsage(outcome.salvagedUsage))
    }

    private fun accumulatedUsage(latest: Usage): Usage = success?.usage?.followedBy(latest) ?: latest

    private fun mergeSuccess(prior: TurnOutcome.Success?, latest: TurnOutcome.Success): TurnOutcome.Success {
        if (prior == null) return latest
        return latest.copy(
            hasToolUse = prior.hasToolUse || latest.hasToolUse,
            incomplete = prior.incomplete || latest.incomplete,
            usage = prior.usage.followedBy(latest.usage),
            text = mergeText(prior.text, latest.text),
            shape = ResponseShape(
                messageClosed = prior.shape.messageClosed || latest.shape.messageClosed,
                outputShape = listOf(prior.shape.outputShape, latest.shape.outputShape)
                    .filter(String::isNotEmpty)
                    .joinToString("; "),
                callCut = latest.shape.callCut,
            ),
            handoffs = latest.handoffs.copy(
                reasoningEnvelopes = prior.handoffs.reasoningEnvelopes + latest.handoffs.reasoningEnvelopes,
                toolSearches = prior.handoffs.toolSearches + latest.handoffs.toolSearches,
                nativePrefix = CodeModeContinuityCapture.followedBy(prior, latest),
            ),
        )
    }

    private fun mergeText(prior: RoundText, latest: RoundText): RoundText = RoundText(
        thinkingText = listOf(prior.thinkingText, latest.thinkingText).filter(String::isNotEmpty).joinToString("\n\n"),
        bodyText = prior.bodyText + latest.bodyText,
        emittedText = prior.emittedText || latest.emittedText,
        emittedThinking = prior.emittedThinking || latest.emittedThinking,
    )

    private fun terminalUsage(failure: TurnOutcome.Failure): Usage =
        failure.partial?.usage?.takeIf { it.reported.isNotEmpty() } ?: failure.salvagedUsage

    private fun mergePartial(
        prior: TurnOutcome.Success,
        latest: TurnOutcome.PartialRound,
        usage: Usage,
    ): TurnOutcome.PartialRound = TurnOutcome.PartialRound(
        text = mergeText(prior.text, latest.text),
        hasToolUse = prior.hasToolUse || latest.hasToolUse,
        reasoningEnvelopes = prior.handoffs.reasoningEnvelopes + latest.reasoningEnvelopes,
        toolTearOpen = latest.toolTearOpen,
        usage = usage,
        nativePrefix = CodeModeContinuityCapture.followedBy(prior, latest),
        nativeDelivery = NativeDeliverySnapshot(
            afterExec = latest.nativeAfterExec,
            deliveredPrefix = deliveredPrefix(prior, latest),
        ),
    )

    /** A prior exec or prose needs its own canonical history; never guess its delivery order here. */
    private fun deliveredPrefix(prior: TurnOutcome.Success, latest: TurnOutcome.PartialRound): List<JsonObject>? {
        if (prior.text.bodyText.isNotEmpty() || prior.handoffs.nativeAfterExec != null) return null
        val prefix = CodeModeContinuityCapture.successItems(prior)
        if (prefix.any { JsonScalars.str(it, "type") != "reasoning" }) return null
        return latest.deliveredNativePrefix?.let { prefix + it }
    }
}
