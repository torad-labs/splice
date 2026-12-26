// PORT-OF: ResponsesStreamTranslator.kt @ f875801 — invariants unchanged: these DECIDE NOTHING —
// they project accumulated turn state into TurnOutcome.Success / TurnOutcome.PartialRound. The one
// code both the success path and the salvage path share.
package splice.dialect.responses.stream

import splice.core.turn.NativeDeliverySnapshot
import splice.core.turn.ResponseShape
import splice.core.turn.RoundHandoffs
import splice.core.turn.RoundText
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.turn.UsageOrigin
import splice.core.turn.UsageServing
import splice.dialect.responses.ResponsesTurnState
import splice.dialect.responses.StreamTurnContext

internal class ResponsesOutcomePayload(ctx: StreamTurnContext) {

    private val harvest = ResponsesHarvest()
    private val customCalls = ResponsesCustomCallParse(ctx.codeMode)

    fun successOutcome(state: ResponsesTurnState): TurnOutcome.Success {
        // First: cutting an answer that was never streamed is what finds its stop.
        val body = bodyText(state)
        val stop = state.stopCut?.matched
        return success(state, body, stop)
    }

    /** The answer's text as the client holds it: cut at the client's stop strings, streamed or not. */
    private fun bodyText(state: ResponsesTurnState): String {
        // Schema JSON was delivered as tool input, not prose for an honesty fallback to emit again.
        if (state.schemaToolEmitted) return ""
        val text = state.nativePrefix?.textOwner?.snapshot(state.textBuf) ?: state.textBuf.toString()
        return state.stopCut?.answer(text, streamed = state.emittedText) ?: text
    }

    private fun success(state: ResponsesTurnState, body: String, stop: String?) = TurnOutcome.Success(
        // A call the output cap cut is nothing the client can run: the turn ends on the cap, not at tool_use.
        hasToolUse = state.hasToolUse && !state.callCut,
        // An answer cut at a stop string ended there, whatever cap the upstream reached after it.
        incomplete = state.incomplete && stop == null,
        usage = Usage(
            state.inputTokens,
            state.outputTokens,
            state.cachedTokens,
            state.reasoningTokens,
            reported = state.reportedUsage.toSet(),
            origin = UsageOrigin(serving = UsageServing(tier = state.servedTier)),
        ),
        text = RoundText(
            thinkingText = state.thinkingBuf.toString(),
            bodyText = body,
            emittedText = state.emittedText,
            emittedThinking = state.emittedThinking,
        ),
        shape = ResponseShape(
            messageClosed = state.messageClosed,
            endedInReasoning = state.endedInReasoning,
            outputShape = harvest.describeOutput(state.finalResponse, state.streamedItemTypes),
            callCut = state.callCut,
        ),
        handoffs = if (state.callCut) cutHandoffs(state) else handoffs(state),
        stopSequence = stop,
    )

    private fun handoffs(state: ResponsesTurnState) = RoundHandoffs(
        reasoningEnvelopes = state.reasoningEnvelopes.toList(),
        // The harvest fallback runs ONLY when the streamed list is empty (needs no dedup): a round
        // that emitted only a search call and was missed by the live capture would otherwise
        // produce a client-visible empty turn through the honesty gate — the worst available failure.
        toolSearches = state.toolSearches.ifEmpty { harvest.harvestToolSearchCalls(state.finalResponse) },
        customCalls = customCalls.merge(state.customCalls, state.finalResponse),
        nativePrefix = state.nativePrefix?.takeIf {
            state.customCalls.isNotEmpty() || customCalls.merge(emptyList(), state.finalResponse).isNotEmpty()
        }?.snapshot(),
        nativeAfterExec = state.nativePrefix?.delivered?.afterExec(),
        nativeOutput = state.nativePrefix?.let { state.nativeOutput.snapshot(state.finalResponse) },
        nativeDelivery = state.nativePrefix?.let {
            NativeDeliverySnapshot(deliveredPrefix = it.delivered.recovery())
        },
    )

    /** A round the output cap cut inside a call hands on no search and no script: nothing may follow the half call the
     *  client holds. Its output is no finished history either, since nobody answers that call. Only a script the
     *  stream already delivered may be running, and its owner checks that the items it was sealed with are still
     *  here, so that round keeps what it streamed and nothing its terminal added. */
    private fun cutHandoffs(state: ResponsesTurnState) = handoffs(state).copy(
        toolSearches = emptyList(),
        customCalls = emptyList(),
        nativeOutput = if (state.customCalls.isEmpty()) null else state.nativeOutput.snapshot(terminal = null),
    )

    /** The salvage payload for mid-stream re-anchoring and failure billing — the wire is at a block
     *  boundary (driveTurn closeAll precedes the terminal decision), and compact turns share the same
     *  re-anchor policy as ordinary turns (ResponsesProvider.reanchorPolicy), so their streamed summary
     *  text and reasoning envelopes must survive for continuation instead of restarting from scratch. */
    fun partialOrNull(state: ResponsesTurnState): TurnOutcome.PartialRound = partialRound(state)

    private fun partialRound(state: ResponsesTurnState): TurnOutcome.PartialRound = TurnOutcome.PartialRound(
        text = RoundText(
            thinkingText = state.thinkingBuf.toString(),
            // Schema JSON was delivered as tool input, not prose for an honesty fallback to emit again.
            bodyText = if (state.schemaToolEmitted) {
                ""
            } else {
                state.nativePrefix?.textOwner?.snapshot(state.textBuf)
                    ?: state.textBuf.toString()
            },
            emittedText = state.emittedText,
            emittedThinking = state.emittedThinking,
        ),
        hasToolUse = state.hasToolUse,
        reasoningEnvelopes = state.reasoningEnvelopes.toList(),
        toolTearOpen = state.toolSalvage.tearOpen,
        usage = usageOf(state),
        nativePrefix = state.nativePrefix?.snapshot(),
        nativeDelivery = NativeDeliverySnapshot(
            afterExec = state.nativePrefix?.delivered?.afterExec(),
            deliveredPrefix = state.nativePrefix?.delivered?.recovery(),
        ),
    )

    /** The round's harvested burn. One reader for both payload shapes (DR-130) so the compact
     *  carve-out above cannot drift from the full one. */
    internal fun usageOf(state: ResponsesTurnState): Usage = Usage(
        inputTokens = state.inputTokens,
        outputTokens = state.outputTokens,
        cachedTokens = state.cachedTokens,
        reasoningTokens = state.reasoningTokens,
        reported = state.reportedUsage.toSet(),
        origin = UsageOrigin(serving = UsageServing(tier = state.servedTier)),
    )
}
