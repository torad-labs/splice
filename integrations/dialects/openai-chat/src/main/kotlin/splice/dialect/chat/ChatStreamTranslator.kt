// NEW: (no Node source): OpenAI Chat Completions SSE → Anthropic SSE via the shared WireSink.
// Chat streaming shape: each frame is {choices:[{delta:{content?, reasoning_content?,
// tool_calls?}, finish_reason?}], usage?}. Text opens lazily on first content delta; a
// reasoning_content field (DeepSeek-style) opens a thinking block; tool_calls stream by index
// (delta.tool_calls[i].function.arguments). Same honesty gates as Responses: no clean end on a
// failure, ClientAbandoned when the client is gone before any finish. finish_reason maps:
// tool_calls→hasToolUse, length→incomplete, stop→the model's closed message, and any value the
// dialect does not know→an honest Failure (ChatTerminalState.onFinish).
//
// HD-24 decomposition (2026-08-17): the frame-shape knowledge, honesty state machine, tool-call
// buffering and usage accounting now live on collaborators (ChatEventRouter, ChatTerminalState,
// ChatToolCalls/ChatToolFrame/ChatFinalToolFold, ChatUsage, ChatProseChannels/ChatProseFold) in
// this same package. This file keeps exactly what the StreamTranslator contract owns: collect the
// flow, run the NF-06 buffer check, flush pending tools, close the sink, and map the terminal.
package splice.dialect.chat

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.JsonObject
import splice.core.turn.ResponseShape
import splice.core.turn.RoundText
import splice.core.turn.TurnOutcome
import splice.core.util.HandledFailures
import splice.upstream.StreamTranslator
import splice.upstream.failure.StreamFailures
import splice.upstream.failure.TerminalStates
import splice.upstream.sse.StopSequenceCut
import splice.upstream.sse.WireSink
import splice.upstream.transport.BufferCapacity

// WIRE-2/3/6 runaway-upstream guard message; the cap itself lives in spi.BufferCapacity (NF-06:
// one definition, three dialects).
private const val RUNAWAY_GUARD_MESSAGE = "chat backend: response exceeded max buffered size; aborting"

public class ChatStreamTranslator(private val ctx: ChatTurnContext) : StreamTranslator {

    private val channels = ChatProseChannels()
    private val toolCalls = ChatToolCalls(ChatToolFrame(), channels)
    private val terminal = ChatTerminalState(toolCalls, ctx)
    private val usage = ChatUsage()
    private val router = ChatEventRouter(channels, toolCalls, ChatFinalToolFold(toolCalls), terminal, usage)

    /** The cut at the client's stop strings, when the request sent any: what it matched ends the turn. */
    private var stopCut: StopSequenceCut? = null

    override suspend fun driveTurn(upstream: Flow<JsonObject>, sink: WireSink): TurnOutcome {
        val out = cutAtStops(sink)
        val unexpected = StreamFailures.read(
            canSettleCancellation = { ctx.watchdogFired() != null },
            canSalvage = ::clientSawContent,
            onIo = { HandledFailures.record("chat.stream_read_io", it) },
        ) {
            upstream
                .takeWhile {
                    // Tool args accumulate both before deferred opens and after explicit-index tools
                    // open; the guard counts both retained surfaces. Stop collection at the cap so
                    // the producer and its upstream response unwind too.
                    val withinCapacity = !BufferCapacity.over(
                        channels.textBuf.length,
                        channels.thinkingBuf.length,
                        toolIndexCount = toolCalls.retainedIndexEntryCount,
                        pendingArgsLen = toolCalls.bufferedArgsChars,
                    )
                    if (!withinCapacity) terminal.runawayGuard = RUNAWAY_GUARD_MESSAGE
                    withinCapacity
                }
                .firstOrNull { evt ->
                    router.onEvent(evt, out)
                    // The backend's last word (its finish with the bill, or an error chunk) ends the read, as the
                    // Responses twin stops at its completed response, instead of waiting for the socket to close.
                    terminal.ended(usage.billed)
                }
        }
        toolCalls.flushPendingTools(out)
        // CX-01: parse each opened tool's accumulated args at terminal; a corrupt/empty tool call
        // becomes a Failure in terminalOutcome, never a Success with a malformed tool_use. Only on a
        // known finish: a stream that tore or stalled mid-arguments always holds incomplete JSON, and
        // latching it here relabelled that tear as the provider's corrupt tool call (the Responses
        // twin's gate, ResponsesStreamTranslator.latchSweptToolBlocks).
        if (terminal.settled && toolCalls.toolArgsInvalid == null) {
            toolCalls.toolArgsInvalid = toolCalls.firstInvalidToolArgs()
        }
        out.closeAll()
        return terminalOutcome(unexpected)
    }

    private fun terminalOutcome(unexpected: RuntimeException?): TurnOutcome = TerminalStates(
        providerFailure = providerFailure(),
        finished = terminal.finished,
        watchdogFired = ctx.watchdogFired(),
    ).terminalPrecedence(
        onFinished = ::successOutcome,
        onWatchdog = { StreamFailures.stalled(it, "chat", ::partialRound) },
        onUnfinished = {
            StreamFailures.unfinished(
                clientGone = ctx.clientGone,
                missing = StreamFailures.MissingTerminal("chat", "finish_reason"),
                unexpected = unexpected,
                tornArguments = { toolCalls.firstInvalidToolArgs() != null },
                partialRound = ::partialRound,
            )
        },
    )

    /** The backend's failure as the turn ends it: an unknown vendor code before any content carries its round, so
     *  ChatResendOnce sends the request once more. */
    private fun providerFailure(): TurnOutcome.Failure? =
        terminal.providerFailure()?.copy(
            salvagedUsage = usage.toUsage(),
            partial = partialRound().takeIf { terminal.resendsOnce() && !clientSawContent() },
        )

    private fun clientSawContent(): Boolean = channels.emittedText || channels.emittedThinking

    /** What this round produced before it died, for [splice.upstream.ReanchorPolicy]. Mirrors
     *  [successOutcome]'s reads so a continuation and a success see the SAME buffers. [toolTearOpen]
     *  is left false on purpose: this dialect buffers tool arguments and flushes them before the
     *  terminal, so a raised [ChatToolCalls.hasToolUse] is already the fact that refuses a
     *  continuation (the controller refuses an open OR committed tool round both ways). */
    private fun partialRound(): TurnOutcome.PartialRound = TurnOutcome.PartialRound(
        text = RoundText(
            thinkingText = channels.thinkingBuf.toString(),
            bodyText = channels.textBuf.toString(),
            emittedText = channels.emittedText,
            emittedThinking = channels.emittedThinking,
        ),
        hasToolUse = toolCalls.hasToolUse,
        usage = usage.toUsage(),
    )

    /** [sink], cut at the client's stop strings when the request sent any. */
    private fun cutAtStops(sink: WireSink): WireSink {
        val cut = ctx.stopSequences.takeIf { it.isNotEmpty() }?.let { StopSequenceCut(sink, it) }
        stopCut = cut
        return cut ?: sink
    }

    private fun successOutcome(): TurnOutcome {
        // First: cutting an answer that was never streamed is what finds its stop.
        val text = channels.textBuf.toString()
        val body = stopCut?.answer(text, streamed = channels.emittedText) ?: text
        return success(body, stopCut?.matched)
    }

    private fun success(body: String, stop: String?): TurnOutcome = TurnOutcome.Success(
        hasToolUse = toolCalls.hasToolUse,
        // An answer cut at a stop string ended there, whatever cap the backend reached after it.
        incomplete = terminal.incomplete && stop == null,
        usage = usage.toUsage(),
        text = RoundText(
            thinkingText = channels.thinkingBuf.toString(),
            bodyText = body,
            emittedText = channels.emittedText,
            emittedThinking = channels.emittedThinking,
        ),
        // A message the model closed itself (finish_reason stop) is its answer, empty or not, as the Responses twin
        // reads a closed message item and the passthrough twin a message_stop after end_turn. Unset, a finished empty
        // answer (Claude Code's prompt-suggestion request asks for silence) was graded empty_model and re-sent as an
        // overloaded error. A stream with no finish, or one that stopped on length, stays the honest empty error.
        shape = ResponseShape(messageClosed = terminal.finished && terminal.endedByModel),
        stopSequence = stop,
    )
}
