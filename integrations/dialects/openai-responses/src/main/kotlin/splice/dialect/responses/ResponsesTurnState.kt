// PORT-OF: ResponsesStreamTranslator.kt @ f875801 — invariants unchanged: every per-turn mutable
// field the reducer and its folds accumulate into, plus the refusal latch (addRefusal) — the one
// operation with call sites on both sides of the event-stream/terminal-backfill split.
package splice.dialect.responses

import kotlinx.serialization.json.JsonObject
import splice.core.turn.GatewayCustomCall
import splice.core.turn.ToolSearchCall
import splice.core.turn.UsageField
import splice.core.turn.UsageMeasure
import splice.core.util.JsonScalars
import splice.dialect.responses.reasoning.ResponsesNativePrefix
import splice.dialect.responses.stream.BlockState
import splice.dialect.responses.stream.ResponsesCompletedOutput
import splice.dialect.responses.stream.ToolSalvage
import splice.upstream.sse.StopSequenceCut
import splice.upstream.transport.BufferCapacity

/**
 * Folds the upstream SSE event stream into per-turn buffers/flags. One shared mutable ledger read
 * and written by [ResponsesEventReducer] and its collaborating folds — the translator reads it
 * after the loop ends to render the terminal outcome.
 */
internal class ResponsesTurnState {

    // Int keys: message/tool blocks use the upstream output_index directly; reasoning blocks
    // use REASONING_KEY_BASE + output_index so the two families never collide and we never
    // allocate "reasoning:$oi" / oi.toString() strings on the hot path.
    val blocks = HashMap<Int, BlockState>()
    private var retainedToolArgsChars = 0L
    val bufferedToolArgsChars: Long get() = retainedToolArgsChars

    fun putBlock(key: Int, block: BlockState) {
        removeBlock(key)
        blocks[key] = block
    }

    fun bufferToolArgs(block: BlockState, text: String) {
        if (block.args.length >= BufferCapacity.MAX_BUFFERED_CHARS) return
        val before = block.args.length
        block.args.append(text)
        retainedToolArgsChars += (block.args.length - before).toLong()
    }

    fun removeBlock(key: Int): BlockState? = blocks.remove(key)?.also {
        retainedToolArgsChars -= it.args.length.toLong()
    }

    var hasToolUse = false

    /** Completed schema text reached the wire as the caller's tool input in this round. */
    var schemaToolEmitted = false

    var emittedText = false

    /** Terminal-only text remains a promotion candidate. A terminal suffix after live text is emitted separately. */
    var terminalTextSuffix: String? = null

    /** The cut at the client's stop strings, when the request sent any: what it matched ends the turn, and the text it
     *  showed is the answer's text. */
    var stopCut: StopSequenceCut? = null

    /** codex-parity active-item tracking (sequential_cutoff, 2026-08-26; codex-rs
     *  session/turn.rs: `active_item` is set by every OutputItemAdded and taken by
     *  OutputItemDone). A reasoning summary_text.done belonging to any OTHER item is a stale
     *  cutoff restatement and is dropped — the id filter that replaces text-matching dedup. */
    var activeItemId: String? = null
    var activeItemOi: Int? = null

    /** CX-09: a thinking block actually reached the sink. NOT the same as thinkingBuf being
     *  non-empty — [ResponsesTerminalBackfill.harvestFallback] refills that buffer from the
     *  completed response object without emitting anything, and that is precisely the turn the
     *  honesty gate must still call empty. */
    var emittedThinking = false

    /** A `message` item reached output_item.done this round (text or not), or the response completed with only
     *  reasoning in its output (ResponsesEventReducer.endedInReasoning). See
     *  [splice.core.turn.TurnOutcome.Success.messageClosed]. */
    var messageClosed = false

    /** The response completed with reasoning alone ([splice.core.turn.ResponseShape.endedInReasoning]). */
    var endedInReasoning = false
    var incomplete = false

    // response.incomplete carrying a non-max_output_tokens reason (content_filter, etc.) — the
    // L3 honesty hole ChatStreamTranslator's contentFiltered branch closes for the chat dialect.
    var contentFiltered = false

    // W4-A (L3): an OpenAI REFUSAL, which is a different wire path from the content filter above —
    // it rides `status: completed`, so [contentFiltered] can never see it. THREE carriers, all
    // previously unread (`grep refusal` over this module returned nothing): the
    // `response.refusal.delta` event, the `response.refusal.done` event that finalizes the refusal
    // text, and a `refusal`-typed content part on the completed item.
    val refusalBuf = StringBuilder()
    var thinkingBuf = StringBuilder()
    var textBuf = StringBuilder()
    var finalResponse: JsonObject? = null

    /** gpt-speed: the `service_tier` the backend says it served this response at, as it spelled it; null until a
     *  response names one. */
    var servedTier: String? = null

    /** The response.failed or error event the backend sent, as it sent it: the head's own reader reads it once, at
     *  the terminal (ResponsesTerminalDecision). */
    var upstreamFailure: JsonObject? = null

    /** The failure or incomplete terminal this round ended on, as protocol vocabulary only: the event type, the
     *  status, the vendor code and error type, or the incomplete reason. Never message text, never an id. */
    var ending: String? = null

    // CX-01: latched when a function_call block closes with malformed/empty argument JSON — a
    // truncated-but-terminated tool call would otherwise reach Claude Code as a corrupt tool_use.
    var toolArgsInvalid: String? = null

    /** The output cap ended the response inside a function call: the client holds a call whose input stops short. */
    var callCut = false
    var inputTokens = 0L
    var outputTokens = 0L
    var cachedTokens = 0L
    var reasoningTokens = 0L
    val reportedUsage = mutableSetOf<UsageField>()
    val measuredUsage = mutableSetOf<UsageMeasure>()

    // splice-reasoning envelopes of this round's encrypted reasoning items: fold replay on a Success, and the
    // re-anchor salvage a cut round's partial carries. Collected when ctx.reasoningCapture.collectEnvelopes, which
    // ResponsesTurnSeams sets on every non-compact turn, fold or not.
    val reasoningEnvelopes = mutableListOf<String>()
    var nativePrefix: ResponsesNativePrefix? = null
    val nativeOutput = ResponsesCompletedOutput()

    // Mid-stream re-anchor salvage (2026-07-24) — see [ToolSalvage].
    val toolSalvage = ToolSalvage()

    // Reasoning-cache capture (RC-1): the round's REAL upstream function_call ids, in order.
    val turnToolIds = mutableListOf<String>()

    /** Every output item this round STREAMED, by `type`, in arrival order. The empty-turn line
     *  reads this because a code-mode model (Astra) can stream an item type this dialect drops
     *  and finish with an empty terminal `output` array — so `finalResponse` shows nothing while
     *  the stream carried the whole (unrendered) round. Evidence only; nothing branches on it. */
    val streamedItemTypes = mutableListOf<String>()

    // tool_search_call items this round emitted (deferred tool surface) — populated only when the
    // gateway declared deferral this turn; empty otherwise (pre-deferral behaviour intact).
    val toolSearches = mutableListOf<ToolSearchCall>()

    /** Custom calls are captured opaque and interpreted only by an explicitly armed round interceptor. */
    val customCalls = mutableListOf<GatewayCustomCall>()

    /** The client holds prose or a call from this round, whether or not the round reached its terminal. */
    val clientHolds: Boolean get() = emittedText || hasToolUse || customCalls.isNotEmpty()

    /** W4-A: fold a refusal fragment into this latch, from any of THREE carriers.
     *
     *  Carrier selection lives here, not at the call sites: `response.refusal.delta` puts the text in
     *  `delta`, while `response.refusal.done` and a `refusal`-typed content part both put a WHOLE copy
     *  in `refusal`. The presence of a `delta` key is the discriminator, so one two-label `when` arm in
     *  the event dispatch and the harvest walk both route through this one function.
     *
     *  TWO guards, closing two different axes; neither replaces the other.
     *  · TYPE — [JsonScalars.strIfString], not [JsonScalars.strOrEmpty]. OpenAI types
     *    ResponseOutputRefusal.refusal and ResponseRefusalDoneEvent.refusal as `string`, so a vendor
     *    shipping a boolean/number FLAG is deviating; strOrEmpty would return the non-blank "false" /
     *    "0" and fail every working turn of that vendor as a provider-reported refusal, inverting G20
     *    onto a backend that denied refusing.
     *  · BLANK — an empty `refusal` field must never trip the gate.
     *
     *  DELTA-WINS accumulation, NOT a prefix/substring dedup. Deltas own the buffer and are appended
     *  VERBATIM; a whole-copy carrier is used only when no delta arrived. Running a whole-message dedup
     *  over the INCREMENTAL carrier deleted every already-seen token, so a token-streamed refusal
     *  shipped garbled ("I won't do that. I won't do anything illegal." → "I won't do that. I anything
     *  illegal") — and carrying the model's own words is the whole point of this gate. The one
     *  condition also keeps the overlapping carriers from double-appending. Capped by the NF-06 buffer
     *  law. */
    fun addRefusal(obj: JsonObject) {
        val isDelta = obj["delta"] != null
        val text = JsonScalars.strIfString(if (isDelta) obj["delta"] else obj["refusal"])
        // Round-2 review: same category error as chat's carrier — isBlank() is a whole-value predicate
        // applied per-frame, which deleted whitespace-only refusal fragments and garbled the verdict.
        if (text.isEmpty()) return
        if (!isDelta && text.isBlank()) return
        if (!isDelta && refusalBuf.isNotBlank()) return
        val room = BufferCapacity.MAX_BUFFERED_CHARS - refusalBuf.length
        refusalBuf.append(text, 0, minOf(text.length, room))
    }
}
