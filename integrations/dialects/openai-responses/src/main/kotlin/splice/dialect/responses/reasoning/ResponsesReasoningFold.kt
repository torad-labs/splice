// PORT-OF: ResponsesStreamTranslator.kt @ f875801 — invariants unchanged: rendering human-readable
// reasoning into thinking blocks — the live-delta path and the late/completed-item path together,
// deliberately, since both call sites must see ONE SummaryDedup instance (the 2026-07-20/07-26
// mirror-duplication invariant this file makes structurally unreachable rather than merely avoided).
package splice.dialect.responses.reasoning

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.turn.SharedSummaryParts
import splice.core.util.JsonScalars
import splice.dialect.responses.ResponsesTurnState
import splice.dialect.responses.StreamTurnContext
import splice.dialect.responses.stream.BlockState
import splice.dialect.responses.stream.DELTA
import splice.dialect.responses.stream.OUTPUT_INDEX
import splice.dialect.responses.stream.ResponsesBufferBudget
import splice.dialect.responses.stream.ResponsesFrameParse
import splice.dialect.responses.stream.ResponsesHarvest
import splice.dialect.responses.stream.SummaryDedup
import splice.upstream.sse.WireSink

private const val PART_SEPARATOR = "\n\n"

// WIRE-4 guard (hardening r1): far above any legitimate single reasoning item's text.
private const val MAX_DEDUP_SPLIT_CHARS = 5_000_000

internal class ResponsesReasoningFold(
    private val ctx: StreamTurnContext,
    private val state: ResponsesTurnState,
    summaryParts: SharedSummaryParts,
    private val budget: ResponsesBufferBudget,
) {

    private val frames = ResponsesFrameParse()
    private val harvest = ResponsesHarvest()

    // Late-reasoning items already emitted, keyed by their reasoning block index. Substring
    // dedup on thinkingBuf dropped a DISTINCT item whose text happened to be a substring of an
    // earlier one, diverging wire from mirror (audit 2026-07-18); track per item instead.
    private val emittedReasoningKeys = HashSet<Int>()
    private val openedReasoningItems = HashSet<Int>()

    // sequential_cutoff restatement dedup — state + decision encapsulated in SummaryDedup.
    private val summaryDedup = SummaryDedup(ctx.summary.dedupeRepeatedParts, summaryParts)

    // Live summary delivery (every mode but cutoff): a header-only part is a status line, rendered
    // once per round per distinct text (V4-450).
    private val prefixSequence = ReasoningPrefixSequence()
    private val statusHeaders = SummaryStatusHeaders(prefixSequence, ResponsesTextOwner(state.thinkingBuf))
    val leadingText = ResponsesLeadingReasoning(
        ReasoningLiteralWriter { oi, text, sink -> append(oi, text, startsPart = false, sink) },
        ReasoningSummaryWriter { oi, release, sink ->
            append(oi, release.text, release.startsPart, sink, release.delivered)
        },
        statusHeaders,
        prefixSequence,
    )
    val pendingChars: Long get() = leadingText.pendingChars
    val liveSummaryItems: Set<Int> get() = statusHeaders.liveKeys

    fun orderedSink(sink: WireSink): WireSink = leadingText.orderedSink(sink)

    // sequential_cutoff mode (codex-rs parity, ported verbatim from session/turn.rs 2026-08-26):
    // the backend streams MULTIPLE reasoning items CONCURRENTLY, and each item's summary stream
    // restates the running summary (same text, re-fired under original AND new item ids). codex
    // IGNORES summary deltas and part.added entirely in this mode and renders ONLY
    // reasoning_summary_text.done events belonging to the ACTIVE item — pure id filtering, no
    // text comparison. ctx.summary.dedupeRepeatedParts is true exactly when the request asked for
    // sequential_cutoff delivery, so it doubles as the mode flag.

    /** The reducer's single reasoning-family arm: dispatch by event type. */
    suspend fun onReasoningEvent(evt: JsonObject, sink: WireSink) {
        when (JsonScalars.strOrEmpty(evt["type"])) {
            "response.reasoning_summary_part.added" -> {
                // A part's first rendered text owns its paragraph break; empty parts leave none.
                if (!ctx.summary.dedupeRepeatedParts) {
                    val oi = JsonScalars.int(evt, OUTPUT_INDEX) ?: 0
                    render(oi, statusHeaders.partAdded(oi, JsonScalars.int(evt, "summary_index")), sink)
                }
            }
            "response.reasoning_summary_text.done" -> onSummaryTextDone(evt, sink)
            "response.reasoning_summary_part.done" -> {
                if (!ctx.summary.dedupeRepeatedParts) onSummaryTextDone(evt, sink)
            }
            else -> onThinkingDelta(evt, sink)
        }
    }

    suspend fun onThinkingDelta(evt: JsonObject, sink: WireSink) {
        val delta = JsonScalars.strOrEmpty(evt[DELTA])
        val summary = JsonScalars.strOrEmpty(evt["type"]) == "response.reasoning_summary_text.delta"
        val oi = JsonScalars.int(evt, OUTPUT_INDEX) ?: 0
        val release = when {
            delta.isEmpty() -> null
            // A completed item the late path rendered is that item's whole text. Its deltas arriving after
            // output_item.done (openai/codex#16801) restate it, and rendering them opened a second block.
            frames.reasoningKey(oi) in emittedReasoningKeys -> null
            // cutoff mode: summary deltas are NOISE (concurrent items interleave and restate; codex
            // `continue`s on ReasoningSummaryDelta). Raw reasoning_text deltas still stream live.
            ctx.summary.dedupeRepeatedParts && summary -> null
            summaryDedup.suppress(oi, delta) -> null
            summary -> statusHeaders.delta(oi, delta, JsonScalars.int(evt, "summary_index"))
            else -> SummaryRelease(delta, startsPart = false)
        }
        render(oi, release, sink)
    }

    /** cutoff mode's ONLY summary render path (codex ReasoningSummaryDone arm): the completed
     *  part text, atomically, iff [renderableSummaryDone] admits it. */
    suspend fun onSummaryTextDone(evt: JsonObject, sink: WireSink) {
        val text = JsonScalars.str(evt, "text") ?: JsonScalars.str(evt["part"] as? JsonObject, "text") ?: return
        val oi = JsonScalars.int(evt, OUTPUT_INDEX) ?: 0
        if (!ctx.summary.dedupeRepeatedParts) {
            // A completed copy may extend the streamed prefix; deliver only its proven missing tail. An item the late
            // path already rendered whole has nothing left to deliver (see onThinkingDelta).
            if (frames.reasoningKey(oi) !in emittedReasoningKeys) {
                render(oi, statusHeaders.done(oi, text, JsonScalars.int(evt, "summary_index")), sink)
            }
            return
        }
        if (!renderableSummaryDone(evt, text) || !statusHeaders.admitsLate(text)) return
        // codex emits a section break for summary_index > 0; block-non-empty is the same boundary
        // without ever leading an empty block with a separator (the first RENDERED part of an
        // item can sit at summary_index > 0 when its restated prefix was dropped).
        render(oi, SummaryRelease(text, startsPart = true, complete = true), sink)
    }

    /** Write [release] into the item's thinking block, opening it on first use; a part's first text
     *  takes the paragraph break when the block already holds text. */
    private suspend fun render(oi: Int, release: SummaryRelease?, sink: WireSink) {
        if (release == null || release.text.isEmpty()) return
        val key = frames.reasoningKey(oi)
        val text = if (state.blocks[key]?.sawDelta == true) {
            release.text
        } else {
            leadingText.hold(oi, release) ?: return
        }
        // Concurrent reasoning items must not move an earlier held literal behind readable text.
        leadingText.settle(sink, discardEmpty = false)
        append(oi, text, release.startsPart, sink, release.delivered)
    }

    private suspend fun append(
        oi: Int,
        text: String,
        startsPart: Boolean,
        sink: WireSink,
        delivered: ResponsesTextRanges? = null,
    ) {
        // Completion snapshots may contain bytes absent from every delta, including at terminal cleanup.
        val separator = separatorChars(oi, startsPart)
        if (budget.failure != null || !budget.within(state, pendingChars + text.length + separator)) return
        val b = ensureThinkingBlock(oi, sink)
        if (startsPart && b.sawDelta) {
            state.thinkingBuf.append(PART_SEPARATOR)
            sink.thinkingDelta(b.index, PART_SEPARATOR)
        }
        b.sawDelta = true
        state.thinkingBuf.append(text)
        sink.thinkingDelta(b.index, text)
        delivered?.append(text.length, state.thinkingBuf)
    }

    private fun separatorChars(oi: Int, startsPart: Boolean): Int {
        val block = state.blocks[frames.reasoningKey(oi)]
        if (block != null) return if (startsPart && block.sawDelta) PART_SEPARATOR.length else 0
        if (oi in openedReasoningItems) return 0
        val noBreak = state.thinkingBuf.isEmpty() || state.thinkingBuf.endsWith("\n")
        return if (noBreak) 0 else PART_SEPARATOR.length
    }

    /** Two filters, one decision. First codex's (session/turn.rs ReasoningSummaryDone arm): the
     *  part must belong to the ACTIVE item — any other item's done is a stale cutoff restatement
     *  (original-id re-fires, or parts of an item that lost the active slot). Id match when both
     *  sides carry one, else output_index (codex matches id; oi is the lite-shape fallback).
     *  Second splice's own: conversation-scoped exact-match dedup. codex tolerates one residual
     *  duplication class (a restated part re-fired under the ACTIVE item's own id — observed live
     *  2026-08-26, item1 si=1 re-delivering item0's part while item1 streamed) and holds no
     *  cross-POST state at all; done-path parts are ATOMIC, so the text match that token-granular
     *  deltas defeated is sound here. Each layer covers the other's blind spot. */
    private fun renderableSummaryDone(evt: JsonObject, text: String): Boolean {
        if (!ctx.summary.dedupeRepeatedParts || text.isEmpty()) return false
        val itemId = JsonScalars.strOrEmpty(evt["item_id"])
        val oi = JsonScalars.int(evt, OUTPUT_INDEX)
        val active = if (itemId.isNotEmpty() && state.activeItemId != null) {
            itemId == state.activeItemId
        } else {
            oi != null && oi == state.activeItemOi
        }
        return active && !summaryDedup.suppress(oi ?: 0, text)
    }

    private suspend fun ensureThinkingBlock(oi: Int, sink: WireSink): BlockState {
        val key = frames.reasoningKey(oi)
        state.blocks[key]?.let { return it }
        // separate multiple reasoning ITEMS in the mirror buffer
        val newItem = openedReasoningItems.add(oi)
        val needsBreak = state.thinkingBuf.isNotEmpty() && !state.thinkingBuf.endsWith("\n")
        if (newItem && needsBreak) {
            state.thinkingBuf.append("\n\n")
        }
        val idx = sink.openThinking()
        state.emittedThinking = true // CX-09: reached the sink, so the client received it
        val blockState = BlockState(idx, sawDelta = false)
        state.blocks[key] = blockState
        return blockState
    }

    suspend fun maybeEmitLateReasoning(item: JsonObject?, oi: Int?, sink: WireSink) {
        if (item == null || oi == null) return
        if (JsonScalars.strOrEmpty(item["type"]) != "reasoning") return
        finishLeadingText(item, oi, sink)
        // cutoff mode: the done-event path is the complete render surface (codex renders nothing
        // from completed items in this mode — a completed item that never went active is a
        // restatement carrier, and re-rendering it is the staircase this port kills).
        if (ctx.summary.dedupeRepeatedParts) return
        // Whole-item copies can carry a body or later part absent from the live deltas.
        if (statusHeaders.sawLive(oi)) {
            (item["summary"] as? JsonArray)?.forEachIndexed { index, part ->
                JsonScalars.str(part as? JsonObject, "text")?.let { text ->
                    render(oi, statusHeaders.done(oi, text, index), sink)
                }
            }
            render(oi, statusHeaders.itemDone(oi), sink)
        } else {
            emitReasoningItemText(item, oi, sink)
        }
    }

    /** Raw deltas may end on a literal '<'. A completed raw snapshot is authoritative when present;
     * otherwise settle the held prefix itself. Removing it first prevents carry-over into the next item. */
    private suspend fun finishLeadingText(item: JsonObject, oi: Int, sink: WireSink) {
        val text = leadingText.completed(item, oi) ?: return
        if (!ReadableReasoning.hasText(text)) return
        render(oi, SummaryRelease(text, startsPart = false, complete = true), sink)
    }

    /** Terminal settlement also discards prefixes that never acquired readable model text. */
    suspend fun finishLeadingText(sink: WireSink) = leadingText.settle(sink, discardEmpty = true)

    /**
     * If the completed reasoning item carries human-readable text we have not already streamed
     * as deltas, open/append a thinking block with it. Prefer free-form content fields, then
     * structured summary parts (see [ResponsesHarvest.reasoningReadableText]).
     */
    private suspend fun emitReasoningItemText(item: JsonObject, outputIndex: Int, sink: WireSink) {
        val raw = harvest.reasoningReadableText(item)
        val existing = state.blocks[frames.reasoningKey(outputIndex)]
        // Already streamed via deltas — don't double-emit (per-ITEM key dedup, not substring —
        // a distinct item whose text substring-matched an earlier one was dropped, audit 2026-07-18).
        val streamedByDeltas = existing != null && existing.sawDelta
        if (raw.isEmpty() || streamedByDeltas) return
        // The item counts as emitted only once its text reaches the sink (below): a copy admitsLate turns away, or one
        // the recap filter empties, showed nothing, so it must not mark the item shown.
        val key = frames.reasoningKey(outputIndex)
        if (key in emittedReasoningKeys || !statusHeaders.admitsLate(raw)) return
        // sequential_cutoff recap arrives through THIS path too (completed items restate prior
        // parts) — same ordered recap model as the delta path, at part granularity. MUST run AFTER
        // every early-return above: the backend can deliver item.done BEFORE the item's remaining
        // deltas (openai/codex#16801 ordering anomaly), and filtering first would record parts whose
        // deltas hadn't arrived — suppressing them both late (sawDelta return) and live (recap
        // match): total summary starvation (found live 2026-07-19).
        // Late-path recap filter: drop the leading recap run + within-item repeats, keep the rest.
        val text = if (ctx.summary.dedupeRepeatedParts && raw.length <= MAX_DEDUP_SPLIT_CHARS) {
            raw.split(PART_SEPARATOR).filter { part -> !summaryDedup.suppress(outputIndex, part) }
                .joinToString(PART_SEPARATOR)
        } else {
            // WIRE-4: splitting an unbounded upstream reasoning delta allocates one substring per
            // separator without limit; beyond the cap dedup is immaterial, so pass it through unsplit.
            raw
        }
        if (text.isEmpty()) return
        emittedReasoningKeys.add(key)
        appendLateReasoning(existing, outputIndex, text, sink)
    }

    /** Open (or reuse) the item's thinking block and append [text] with a paragraph separator. */
    private suspend fun appendLateReasoning(existing: BlockState?, outputIndex: Int, text: String, sink: WireSink) {
        val b = existing ?: run {
            if (state.thinkingBuf.isNotEmpty() && !state.thinkingBuf.endsWith("\n")) state.thinkingBuf.append("\n\n")
            val idx = sink.openThinking()
            state.emittedThinking = true // CX-09: reached the sink, so the client received it
            BlockState(idx, sawDelta = false).also { state.blocks[frames.reasoningKey(outputIndex)] = it }
        }
        if (state.thinkingBuf.isNotEmpty() && !state.thinkingBuf.endsWith("\n")) {
            state.thinkingBuf.append("\n\n")
            sink.thinkingDelta(b.index, "\n\n")
        }
        state.thinkingBuf.append(text)
        sink.thinkingDelta(b.index, text)
        b.sawDelta = true
    }
}
