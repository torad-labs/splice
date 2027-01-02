// PORT-OF: server/src/codex/stream.mjs runStreamTurn @ pre-public-port-baseline, event-for-event — its comments
// are the spec; every rule below pins a shipped bug:
//   - tool_use opens EAGERLY on output_item.added; text/reasoning open LAZILY on first delta
//     (empty thinking widgets otherwise);
//   - reasoning prose parts join with "\n\n" in one block. A completed standalone status can
//     close early; later parts reopen on a fresh index, never the stopped one (v24 truncation);
//   - completed summaries can supply a missing suffix; sequential_cutoff renders only the active
//     item's reasoning_summary_text.done atomically and ignores its summary deltas;
//   - tool args stream as input_json_delta on the SAME wire block index;
//   - response completion ends the read immediately; failure events remain captured while reading;
//   - encrypted replay items stay in server-owned history, not client thinking blocks;
//   - harvest fallback merges the terminal object's text/thinking when deltas were sparse
//     (weak-text preference rules);
//   - honest failures: upstreamFailure -> read by the head's reader; watchdog-fired -> overloaded; stream end
//     without response.completed -> ClientAbandoned if the client is gone, else truncated.
// RESPONSIBILITY SPLIT (pinned P2-MACH slot note): promote-to-text, empty-compact/empty-model
// honesty, mirror, and terminal emission live in the GATEWAY pipeline; buffers ride
// TurnOutcome.Success.
//
// DECOMPOSITION (HD-24, f875801): the event fold, the terminal decision and the per-turn state
// moved to siblings in this package (ResponsesEventReducer, ResponsesItemFold,
// ResponsesReasoningFold, ResponsesReasoningReplay, ResponsesTerminalDecision,
// ResponsesOutcomePayload, ResponsesTerminalBackfill, ResponsesTurnState, ResponsesBlocks,
// SummaryDedup, ResponsesFrameParse, ResponsesToolSearchParse, StreamTurnContext). This file keeps
// only the SPI entry point: drive the stream, then hand the accumulated state to the terminal
// decision.
package splice.dialect.responses.stream

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.turn.SharedSummaryParts
import splice.core.turn.TurnOutcome
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.dialect.responses.FailureReading
import splice.dialect.responses.ResponsesTurnState
import splice.dialect.responses.StreamTurnContext
import splice.dialect.responses.reasoning.ResponsesReasoningFold
import splice.dialect.responses.reasoning.ResponsesReasoningReplay
import splice.upstream.StreamTranslator
import splice.upstream.ToolNameShortener
import splice.upstream.failure.StreamFailures
import splice.upstream.sse.StopSequenceCut
import splice.upstream.sse.WireSink
import java.io.IOException
import java.util.concurrent.CancellationException

internal class ResponsesStreamTranslator(
    private val ctx: StreamTurnContext,
    private val names: ToolNameShortener = ToolNameShortener(),
    /** daemon.log, tagged with the provider, for the one line a round that ends failed or incomplete gets. The
     *  default drops it for tests that do not read it. */
    private val log: LogSink = LogSink { },
    private val outputToolName: String? = null,
    /** The caller's schema the structured answer is brought back to, when the backend held a stricter form of it. */
    private val answerSchema: JsonObject? = null,
    /** The head's own reading of a failure event its backend sends (ResponsesTerminalDecision). */
    private val reading: FailureReading = FailureReading(),
    /** The client's stop strings (TurnRoute.stopSequences). Responses has no stop parameter, so the answer is cut
     *  at them here, on its way to the client. */
    private val stopSequences: List<String> = emptyList(),
    private val throughCaller: Boolean = false,
) : StreamTranslator {

    private val bufferBudget = ResponsesBufferBudget()
    private val payload = ResponsesOutcomePayload(ctx)
    private val schema = ResponsesSchemaOutput(outputToolName, answerSchema)

    /** V4-242: the read error that ended the stream, if one did, so the truncated ending can say what
     *  the upstream did instead of only that the stream stopped. */
    private var tear: IOException? = null

    override suspend fun driveTurn(upstream: Flow<JsonObject>, sink: WireSink): TurnOutcome =
        if (ctx.summary.dedupeRepeatedParts) {
            // One lease + lock for the COMPLETE translator round, never the delta hot loop. A
            // conversation entry cannot expire while this round waits or runs.
            ctx.summary.roundScope.withRound { summaryParts -> driveRound(upstream, sink, summaryParts) }
        } else {
            driveRound(upstream, sink, ctx.summary.partsShared)
        }

    private suspend fun driveRound(
        upstream: Flow<JsonObject>,
        sink: WireSink,
        summaryParts: SharedSummaryParts,
    ): TurnOutcome {
        val state = ResponsesTurnState()
        val attempt = try {
            Cancellables.runCatchingCleanup { reduceRound(upstream, sink, summaryParts, state) }
        } catch (cancelled: CancellationException) {
            if (!terminalSeen(state)) throw cancelled
            return interruptedOutcome(state)
        }
        return attempt.getOrElse { cleanupFailure(state, it) }
    }

    private suspend fun reduceRound(
        upstream: Flow<JsonObject>,
        sink: WireSink,
        summaryParts: SharedSummaryParts,
        state: ResponsesTurnState,
    ): TurnOutcome {
        val reasoningFold = ResponsesReasoningFold(ctx, state, summaryParts, bufferBudget)
        val ordered = reasoningFold.orderedSink(sink)
        // The client's stop strings, which Responses cannot take, cut the text on its way out (StopSequenceCut).
        val cut = stopSequences.takeIf { it.isNotEmpty() }?.let { StopSequenceCut(ordered, it) }
        state.stopCut = cut
        val orderedSink = cut ?: ordered
        val replay = ResponsesReasoningReplay(ctx, state, names)
        val itemFold = ResponsesItemFold(
            state,
            reasoningFold,
            replay,
            names,
            outputToolName,
            snapshot = CompletedItemSnapshot { payload.successOutcome(state) },
            codeMode = ctx.codeMode,
        )
        val reducer = ResponsesEventReducer(state, itemFold, reasoningFold)
        val cleanup = ResponsesRoundCleanup(state, replay, bufferBudget, reasoningFold)
        val unexpected = StreamFailures.read(
            canSettleCancellation = { ctx.signals.watchdogFired() != null || terminalSeen(state) },
            canSalvage = { state.emittedText || state.emittedThinking || state.reasoningEnvelopes.isNotEmpty() },
            onIo = { tear = it },
            cleanup = {
                try {
                    cleanup.close(itemFold, sink, terminalSeen(state))
                } finally {
                    // Even interrupted cleanup must reject malformed arguments before billing a completion.
                    latchSweptToolBlocks(state)
                }
            },
        ) {
            val events = if (throughCaller) ResponsesCallerCalls().translate(upstream, bufferBudget) else upstream
            events
                .takeWhile { bufferBudget.within(state, reasoningFold.pendingChars) }
                .firstOrNull { evt ->
                    reducer.onEvent(evt, orderedSink)
                    // Protocol completion releases callbacks and usage without awaiting transport EOF.
                    state.finalResponse != null
                }
        }

        // The cleanup's harvest has read the final snapshot: its text past the stream is read on from what the cut
        // holds, so a stop split between the two is found, and what is held with no stop after it is the answer's end.
        cut?.let { state.terminalTextSuffix = it.finish(state.terminalTextSuffix) }
        reasoningFold.finishLeadingText(sink)
        // A parsed terminal owns real usage. Late reader cancellation cannot interrupt its cleanup or accounting.
        return relabelUnrecognised(finishPreservingTerminal(state, sink), unexpected)
    }

    private suspend fun finishPreservingTerminal(
        state: ResponsesTurnState,
        sink: WireSink,
    ): TurnOutcome = if (terminalSeen(state)) {
        withContext(NonCancellable) { finishRound(state, sink) }
    } else {
        finishRound(state, sink)
    }

    private fun terminalSeen(state: ResponsesTurnState): Boolean =
        state.finalResponse != null || state.upstreamFailure != null

    /** Interrupted cleanup may not have reached the terminal harvest in ResponsesRoundCleanup. */
    private fun interruptedOutcome(state: ResponsesTurnState): TurnOutcome {
        ResponsesTerminalBackfill().harvestFallback(state)
        return billedOutcome(state)
    }

    private fun cleanupFailure(state: ResponsesTurnState, error: Throwable): TurnOutcome {
        if (!terminalSeen(state)) throw error
        val terminal = interruptedOutcome(state)
        if (terminal is TurnOutcome.Failure) {
            val partial = terminal.partial ?: return terminal
            return terminal.copy(partial = null, salvagedUsage = partial.usage + terminal.salvagedUsage)
        }
        return TurnOutcome.Failure(
            cause = FailureCause.Splice.Internal(),
            at = Position(Moment.MID_CONTENT, streamBegan = true),
            evidence = FailureEvidence("splice: response cleanup failed (${SafeFailureText.render(error)})"),
            salvagedUsage = payload.usageOf(state),
        )
    }

    private fun billedOutcome(state: ResponsesTurnState): TurnOutcome {
        bufferBudget.within(state, heldChars = 0)
        schema.latchUndelivered(state)
        val outcome = ResponsesTerminalDecision(ctx, payload, reading)
            .terminalOutcome(state, bufferBudget.failure, tear)
        return if (outcome is TurnOutcome.Failure && outcome.partial == null) {
            outcome.copy(salvagedUsage = payload.usageOf(state))
        } else {
            outcome
        }
    }

    private suspend fun finishRound(
        state: ResponsesTurnState,
        sink: WireSink,
    ): TurnOutcome {
        sink.closeAll()
        state.terminalTextSuffix?.let { (state.stopCut ?: sink).addTextBlock(it) }
        schema.emit(state, sink)
        val outcome = billedOutcome(state)
        state.ending?.let { log("upstream round ended on $it") }
        captureTurnReasoning(state, outcome)
        return outcome
    }

    /** Keep Responses' cause and salvage. Only the evidence changes, and never over a watchdog verdict. */
    private fun relabelUnrecognised(outcome: TurnOutcome, unexpected: RuntimeException?): TurnOutcome {
        val failure = outcome as? TurnOutcome.Failure ?: return outcome
        val e = unexpected ?: return outcome
        return if (ctx.signals.watchdogFired() == null) {
            failure.copy(evidence = failure.evidence.copy(message = StreamFailures.unexpectedMessage("splice", e)))
        } else {
            outcome
        }
    }

    /** DR-106: the closeAll sweep is a THIRD tool-block close path — an upstream that streamed
     *  partial arguments and then went straight to response.completed (no arguments.done, no
     *  output_item.done) had the block swept closed with NO CX-01 validation, grading a clean
     *  Success that hands the client truncated tool JSON. Latch before the sweep; same latch,
     *  same first-reason-wins as the arguments.done and output_item.done paths. Two scope gates,
     *  each pinned by a neighbor: a stream with no completed response is the TEAR path
     *  (ToolSalvage owns it — latching here nulled the poison-tear partial), and a completed
     *  block that never saw an args event keeps its pre-fix Success (the undeclared-tool capture
     *  pin; the .done paths still latch {} when a done event arrives).
     *
     *  A response that stopped on max_output_tokens cut its arguments: they are not the backend's corrupt
     *  JSON, whichever close path met them first, and a re-send meets the same cap. The turn ends on the
     *  cap instead, as the passthrough twin's does. */
    private fun latchSweptToolBlocks(state: ResponsesTurnState) {
        if (state.finalResponse == null) return
        val capped = state.incomplete && !state.contentFiltered
        val frames = ResponsesFrameParse()
        val invalid = state.toolArgsInvalid ?: state.blocks.values
            .filter { it.tool && (it.sawDelta || capped) }
            .firstNotNullOfOrNull { frames.invalidToolArgsReason(it.args.toString()) }
        state.callCut = capped && invalid != null
        state.toolArgsInvalid = invalid.takeUnless { capped }
    }

    /** RC-1 capture: only a SUCCESSFUL tool-use round seeds the reasoning cache — the client
     *  will come back with these tool ids and the injection needs the plan that produced them.
     *  A compaction seeds nothing (its own reasoning is never stored); its Success ends the
     *  conversation's reasoning instead (V4-334). */
    private fun captureTurnReasoning(state: ResponsesTurnState, outcome: TurnOutcome) {
        // The round reached its terminal, or the client holds prose or a call from it even though it failed after: the
        // reasoning the turn holds is history. A round that ended with neither leaves its reasoning to no request.
        if (outcome is TurnOutcome.Success || state.clientHolds) ctx.reasoningCapture.onTurn.kept()
        if (outcome !is TurnOutcome.Success) return
        when {
            ctx.compact -> ctx.reasoningCapture.onTurn.compacted()
            ctx.reasoningCapture.history != null -> Unit // Exact positions supersede the old tool-only placement.
            !outcome.hasToolUse -> Unit
            state.turnToolIds.isNotEmpty() && state.reasoningEnvelopes.isNotEmpty() ->
                ctx.reasoningCapture.onTurn(state.turnToolIds.toList(), state.reasoningEnvelopes.toList())
        }
    }
}
