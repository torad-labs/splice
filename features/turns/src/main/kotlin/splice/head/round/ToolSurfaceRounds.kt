package splice.head.round

import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.head.surface.GuardedCalls
import splice.head.surface.ToolErrorContinuation
import splice.head.surface.ToolSurfaceGuardSink
import splice.head.wire.StatusGate
import splice.upstream.RoundBody
import splice.upstream.RoundResult
import splice.upstream.ToolSearchWire
import splice.upstream.sse.WireSink

/** One budget across the entire drive, including retries, folds and re-anchors. */
internal class ToolSurfaceRounds(
    private val surface: ActiveToolSurface,
    private val continuation: ToolErrorContinuation,
    private val statusGate: StatusGate?,
) {
    private var absorbed = 0

    suspend fun post(body: RoundBody, sink: WireSink, post: PostRoundToSink): RoundResult {
        var sent = body
        var spent: Usage? = null
        while (true) {
            val guard = ToolSurfaceGuardSink(sink, surface)
            val posted = post(sent, guard)
            val outcome = (posted as? RoundResult.Outcome)?.outcome ?: return posted
            val billed = billed(outcome, spent)
            if (billed !is TurnOutcome.Success) {
                // Even a completed hidden call cannot be salvaged as a client-visible tool use.
                val failure = billed as? TurnOutcome.Failure
                val partial = failure?.partial
                val kept = if (partial != null && guard.calls.hidden.isNotEmpty()) {
                    failure.copy(partial = partial.copy(toolTearOpen = true))
                } else {
                    billed
                }
                return RoundResult.Outcome(kept)
            }
            val calls = guard.calls
            val checked = checkedHandoffs(billed, calls)
            val next = next(calls, sent, checked)
            if (next == null) return finish(sink, calls, checked)
            spent = next.usage
            absorbed++
            sent = next.body
        }
    }

    private data class Again(val body: RoundBody, val usage: Usage)

    private fun next(calls: GuardedCalls, sent: RoundBody, outcome: TurnOutcome.Success): Again? {
        if (calls.hidden.isEmpty() || refuse(outcome)) return null
        val pending = outcome.handoffs.customCalls.isNotEmpty() || outcome.handoffs.toolSearches.isNotEmpty()
        if (calls.shown || pending) return null
        return continuation.next(sent, calls.hidden.values)?.let { Again(it, outcome.usage) }
    }

    private suspend fun finish(sink: WireSink, calls: GuardedCalls, outcome: TurnOutcome.Success): RoundResult = when {
        calls.hidden.isEmpty() -> RoundResult.Outcome(outcome)
        refuse(outcome) -> refused(calls, outcome.usage)
        else -> explained(sink, calls, outcome)
    }

    private fun checkedHandoffs(outcome: TurnOutcome.Success, calls: GuardedCalls): TurnOutcome.Success {
        val handoffs = outcome.handoffs
        if (handoffs.customCalls.isEmpty() && handoffs.toolSearches.isEmpty()) return outcome
        val kept = handoffs.copy(
            customCalls = handoffs.customCalls.filter { allowed(it.name, calls) },
            toolSearches = handoffs.toolSearches.filter { allowed(ToolSearchWire.TOOL_SEARCH_NAME, calls) },
        )
        return outcome.copy(handoffs = kept)
    }

    private fun allowed(name: String, calls: GuardedCalls): Boolean {
        if (surface.policy.isToolAllowed(name)) return true
        calls.hide("", name)
        return false
    }

    private fun refuse(outcome: TurnOutcome.Success): Boolean =
        surface.policy.disallowedCallMode == DisallowedToolCallMode.REFUSE ||
            absorbed >= MAX_ABSORBED || outcome.incomplete

    private fun refused(calls: GuardedCalls, usage: Usage): RoundResult {
        // A model has already answered. Even if all of its content was hidden, this is an in-band
        // failure, not an HTTP refusal of the client request. Collect has no streaming status gate.
        statusGate?.open()
        val detail = calls.hidden.values.first().detail
        return RoundResult.Outcome(
            TurnOutcome.Failure(
                cause = FailureCause.Splice.Declined(Decline.ToolPolicyDisallowed(detail)),
                at = Position(Moment.MID_CONTENT, streamBegan = true),
                evidence = FailureEvidence(detail),
                salvagedUsage = usage,
            ),
        )
    }

    private suspend fun explained(sink: WireSink, calls: GuardedCalls, outcome: TurnOutcome.Success): RoundResult {
        val error = calls.hidden.values.joinToString("\n") { "[tool_policy_error] ${it.detail}" }
        sink.addTextBlock(error)
        val text = outcome.text.copy(bodyText = outcome.text.bodyText + error, emittedText = true)
        return RoundResult.Outcome(outcome.copy(hasToolUse = calls.visibleTool, text = text))
    }

    private fun billed(outcome: TurnOutcome, spent: Usage?): TurnOutcome {
        if (spent == null) return outcome
        return when (outcome) {
            is TurnOutcome.Success -> outcome.copy(usage = spent.followedBy(outcome.usage))
            is TurnOutcome.Failure -> outcome.copy(salvagedUsage = spent.followedBy(outcome.salvagedUsage))
            is TurnOutcome.ClientAbandoned -> outcome.copy(salvagedUsage = spent.followedBy(outcome.salvagedUsage))
        }
    }
}

// Allow correction after a tool error but bound a provider that keeps attempting the same denied action.
private const val MAX_ABSORBED = 2
