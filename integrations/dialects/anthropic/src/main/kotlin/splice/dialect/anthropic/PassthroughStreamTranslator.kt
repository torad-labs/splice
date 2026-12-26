// NEW: (no Node source) upstream Anthropic Messages SSE -> shared WireSink. Kimi's /coding surface
// already speaks the Anthropic event grammar, so this is a near-passthrough that only re-indexes
// blocks onto the sink and enforces two subtle contracts:
//   1. SIGNATURE SYNTHESIS EXACTLY-ONCE, and only when the head asks for it
//      (PassthroughQuirks.synthesizeSignatures): Claude Code silently discards a response whose
//      thinking blocks never receive a signature_delta, and Kimi never sends one. We forward an
//      upstream signature if it arrives, else synthesize ONE at block close — never both. An
//      upstream that SIGNS and VERIFIES leaves this off: a block truncated before its signature
//      would otherwise persist a forged signature into the transcript and hand it back next turn.
//      (PassthroughBlockRegistry — registry, latch and open/close are one file for that reason.)
//   2. USAGE NORMALIZATION: Anthropic usage is already disjoint (input excludes cache), but
//      HeadServer's generic payload builder subtracts cachedTokens from inputTokens (OpenAI
//      inclusive convention). So we pre-add the cache buckets back into inputTokens and report
//      cachedTokens = cache_read, making the downstream subtraction reproduce the disjoint numbers.
//      (PassthroughUsage.)
// L3 honesty is identical to the chat translator: a truncated/failed stream is a retryable Failure,
// never a clean success; ClientAbandoned when the client vanished before any finish.
//
// HD-25 decomposition (2026-08-18): the frame-shape knowledge, block/signature invariant, honesty
// state machine, prose buffers and usage accounting now live on collaborators (PassthroughEventRouter,
// PassthroughBlockRegistry/PassthroughBlocks, PassthroughTerminalState, PassthroughProseChannels,
// PassthroughUsage) in this same package. This file keeps exactly what the StreamTranslator contract
// owns: collect the flow, run the NF-06 buffer check, close the sink, and map the terminal.
package splice.dialect.anthropic

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.JsonObject
import splice.core.turn.ResponseShape
import splice.core.turn.RoundText
import splice.core.turn.TurnOutcome
import splice.core.util.HandledFailures
import splice.upstream.StreamTranslator
import splice.upstream.ToolNameShortener
import splice.upstream.failure.StreamFailures
import splice.upstream.failure.TerminalStates
import splice.upstream.sse.WireSink
import splice.upstream.transport.BufferCapacity

public class PassthroughStreamTranslator(
    private val ctx: PassthroughTurnContext,
    private val quirks: PassthroughQuirks,
    names: ToolNameShortener = ToolNameShortener(),
) : StreamTranslator {

    private val channels = PassthroughProseChannels()
    private val blocks = PassthroughBlockRegistry(ctx, quirks, channels, names)
    private val terminal = PassthroughTerminalState(quirks, blocks, ctx)
    private val usage = PassthroughUsage()
    private val router = PassthroughEventRouter(blocks, terminal, usage)

    override fun prepareSink(sink: WireSink): Unit = sink.deferMessageStart()

    override suspend fun driveTurn(upstream: Flow<JsonObject>, sink: WireSink): TurnOutcome {
        val unexpected = StreamFailures.read(
            canSettleCancellation = { ctx.watchdogFired() != null },
            canSalvage = ::clientSawContent,
            onIo = { HandledFailures.record("passthrough.stream_read_io", it) },
        ) {
            upstream
                // NF-06: the shared runaway valve Chat already had. takeWhile (not a skip inside
                // collect) so the first breach CANCELS collection and Flow unwinds the upstream —
                // otherwise a still-streaming upstream keeps the turn slot and quota live until it
                // chooses to close, with every later event consumed and thrown away. Count the block
                // registry and tool arguments too — neither lives in the prose buffers.
                .takeWhile {
                    val withinCapacity = !BufferCapacity.over(
                        channels.textBuf.length,
                        channels.thinkingBuf.length,
                        toolIndexCount = blocks.trackedBlockCount,
                        pendingArgsLen = blocks.bufferedToolArgsChars,
                    )
                    if (!withinCapacity) terminal.latchRunawayGuard()
                    withinCapacity
                }
                .collect { evt -> router.onEvent(evt, sink) }
        }
        sink.closeAll()
        return terminalOutcome(unexpected)
    }

    private fun terminalOutcome(unexpected: RuntimeException?): TurnOutcome = TerminalStates(
        providerFailure = terminal.providerFailure()?.copy(salvagedUsage = usage.toUsage()),
        finished = terminal.finished,
        watchdogFired = ctx.watchdogFired(),
    ).terminalPrecedence(
        onFinished = ::successOutcome,
        onWatchdog = { StreamFailures.stalled(it, quirks.providerTag, ::partialRound) },
        onUnfinished = {
            StreamFailures.unfinished(
                clientGone = ctx.clientGone,
                missing = StreamFailures.MissingTerminal(quirks.providerTag, "terminal event"),
                unexpected = unexpected,
                partialRound = ::partialRound,
            )
        },
    )

    private fun clientSawContent(): Boolean = channels.emittedText || channels.emittedThinking

    /** What this round produced before it died, for [ReanchorPolicy]. Mirrors successOutcome's
     *  reads so a continuation and a success see the SAME buffers. */
    private fun partialRound(): TurnOutcome.PartialRound = TurnOutcome.PartialRound(
        text = RoundText(
            thinkingText = channels.thinkingBuf.toString(),
            bodyText = channels.textBuf.toString(),
            emittedText = channels.emittedText,
            emittedThinking = channels.emittedThinking,
        ),
        hasToolUse = blocks.hasToolUse,
        toolTearOpen = blocks.toolTearOpen,
        usage = usage.toUsage(),
    )

    private fun successOutcome(): TurnOutcome = TurnOutcome.Success(
        hasToolUse = blocks.hasToolUse,
        incomplete = terminal.incomplete,
        usage = usage.toUsage(),
        text = RoundText(
            thinkingText = channels.thinkingBuf.toString(),
            bodyText = channels.textBuf.toString(),
            emittedText = channels.emittedText,
            emittedThinking = channels.emittedThinking,
        ),
        // A message the model closed itself (message_stop after end_turn or stop_sequence) is its answer, empty or
        // not: graded empty_model, Claude Code's prompt-suggestion requests, whose prompt asks for silence, became
        // overloaded errors the client re-sent three times at ~300k cached tokens each (24 turns on Oct 12). A stream
        // with no message_stop, or one that stopped on max_tokens, is still the honest empty error.
        shape = ResponseShape(
            messageClosed = terminal.finished && router.endedByModel,
            outputShape = router.describeOutput(),
        ),
    )
}
