// PORT-OF: ResponsesStreamTranslator.kt @ f875801 — invariants unchanged: the output_item / text /
// tool-args family — everything that opens and closes a wire block.
package splice.dialect.responses.stream

import kotlinx.serialization.json.JsonObject
import splice.core.turn.TurnOutcome
import splice.core.util.JsonScalars
import splice.dialect.responses.ResponsesTurnState
import splice.dialect.responses.reasoning.ResponsesMessageDelivery
import splice.dialect.responses.reasoning.ResponsesReasoningFold
import splice.dialect.responses.reasoning.ResponsesReasoningReplay
import splice.dialect.responses.tools.ResponsesToolSearchParse
import splice.upstream.SyntheticToolIds
import splice.upstream.ToolNameShortener
import splice.upstream.sse.CustomToolSource
import splice.upstream.sse.WireSink

/** Captures accumulated history immediately before a completed custom item can dispatch. */
internal fun interface CompletedItemSnapshot {
    public operator fun invoke(): TurnOutcome.Success
}

// why: the evidence is one log line. A round that ends empty streamed a handful of items, each a type or a few counts.
private const val MAX_EVIDENCE_ITEMS = 64
private const val MAX_EVIDENCE_CHARS = 200

internal class ResponsesItemFold(
    private val state: ResponsesTurnState,
    private val reasoningFold: ResponsesReasoningFold,
    private val replay: ResponsesReasoningReplay,
    private val names: ToolNameShortener = ToolNameShortener(),
    private val outputToolName: String? = null,
    private val snapshot: CompletedItemSnapshot? = null,
    codeMode: Boolean = false,
) {

    val execProgress = ResponsesExecProgress()
    private val frames = ResponsesFrameParse()
    private val customCalls = ResponsesCustomCallParse(codeMode)
    private val harvest = ResponsesHarvest()
    private val messages = ResponsesMessageDelivery()
    private val syntheticIds = SyntheticToolIds()

    suspend fun onItemAdded(evt: JsonObject, sink: WireSink) {
        val item = evt["item"] as? JsonObject ?: return
        recordItem(JsonScalars.strOrEmpty(item["type"]).ifEmpty { "?" })
        val oi = messages.index(
            JsonScalars.str(item, "id"),
            JsonScalars.int(evt, OUTPUT_INDEX) ?: JsonScalars.int(item, "index"),
        ) ?: state.blocks.size
        messages.added(item, oi)
        state.nativePrefix?.delivered?.added(oi, item)
        execProgress.added(item, oi, sink)
        // codex parity: EVERY added item (reasoning, message, function_call, search) becomes the
        // active item; summary done-events are rendered only while their item is active.
        state.activeItemId = JsonScalars.strOrEmpty(item["id"]).ifEmpty { null }
        state.activeItemOi = oi
        if (JsonScalars.strOrEmpty(item["type"]) == "function_call" && !customCalls.isWait(item)) {
            // DR-107: an added at an already-open output_index EVICTED the live block map-only —
            // its wire stayed open (start, no stop) and its args were never validated (no CX-01
            // latch possible), orphaning tool AND text blocks alike on index reuse. Close and
            // validate the occupant through the one sanctioned path before opening the new block.
            if (state.blocks[oi] != null) closeOpenBlocks(oi, sink)
            // A JsonNull call_id/name must not leak onto the wire as the literal string "null" —
            // strOrEmpty keeps both filtered so the empty-fallback chain below still triggers
            // (review 2026-07-22 round 3).
            val rawId = JsonScalars.strOrEmpty(item["call_id"]).ifEmpty { JsonScalars.strOrEmpty(item["id"]) }
            // The id rides back in every later request as this call's call_id: SyntheticToolIds keeps it unique
            // across turns, since call pairing keeps one call per id.
            val id = rawId.ifEmpty { syntheticIds.mint() }
            if (rawId.isNotEmpty()) state.turnToolIds.add(rawId)
            val wireName = JsonScalars.strOrEmpty(item["name"])
            val idx = sink.openTool(id = id, name = names.restore(wireName))
            state.putBlock(oi, BlockState(idx, sawDelta = false, tool = true))
            state.hasToolUse = true
            state.toolSalvage.opened(oi)
        }
        // reasoning + message (text) blocks open lazily on their first delta —
        // avoids empty thinking widgets when a reasoning item carries no summary
    }

    // Split into onItemDone + 2 collaborator operations (detekt 2026-07-24: CyclomaticComplexMethod
    // 11 -> the class already sits at TooManyFunctions' ceiling, so the extraction cannot be a new
    // member — see closeOpenBlocks / ResponsesReasoningReplay.collect).
    suspend fun onItemDone(evt: JsonObject, sink: WireSink) {
        val item = evt["item"] as? JsonObject
        val oi = messages.index(
            JsonScalars.str(item, "id"),
            JsonScalars.int(evt, OUTPUT_INDEX) ?: JsonScalars.int(item, "index"),
        )
        state.nativeOutput.collect(item, oi, enabled = state.nativePrefix != null)
        // codex parity: OutputItemDone takes the active item — a summary done-event arriving
        // between items (or after a later item started) is stale and must not render.
        state.activeItemId = null
        state.activeItemOi = null
        // tool_search_call has no open wire block and must not touch hasToolUse/turnToolIds — a
        // synthetic/foreign id there would mis-key the reasoning cache (a known prior bug class).
        if (item != null && JsonScalars.strOrEmpty(item["type"]) == TOOL_SEARCH_CALL) {
            captureToolSearch(item)
            return
        }
        if (item != null) {
            customCalls.parse(item)?.let { call ->
                state.customCalls.add(call)
                state.nativePrefix?.seal(oi, call)
                sink.customToolSource(splice.upstream.sse.CustomToolSource.Completed(call, snapshot?.invoke()))
            }
        }
        val completedMessage = completeMessage(item, oi, sink)
        // Some backends only attach readable reasoning on the completed item (no per-token
        // summary deltas). Surface that text NOW so Claude Code's thinking UI fills live,
        // not only via the end-of-turn harvest fallback.
        reasoningFold.maybeEmitLateReasoning(item, oi, sink)
        maybeHarvestLateToolArgs(item, oi, sink)
        recordDoneDetail(item)
        closeOpenBlocks(oi, sink)
        if (item == null) return
        if (!completedMessage) replay.collect(item, oi)
        continuity(sink)
    }

    suspend fun continuity(sink: WireSink) {
        val callId = state.nativePrefix?.delivered?.callId ?: return
        val outcome = snapshot?.invoke() ?: return
        sink.customToolSource(CustomToolSource.Continuity(callId, outcome))
    }

    private suspend fun completeMessage(item: JsonObject?, oi: Int?, sink: WireSink): Boolean {
        if (JsonScalars.str(item, "type") != "message") return false
        state.messageClosed = true
        val completion = replay.collect(checkNotNull(item), oi)
        completion?.let { (key, suffix) ->
            val existing = state.blocks[key]
            if (suffix.isNotEmpty()) {
                when {
                    outputToolName != null -> {
                        state.textBuf.append(suffix)
                        state.nativePrefix?.ownership?.representedSuffix(key, suffix.length)
                        replay.messageUndelivered()
                    }
                    existing?.tool != true -> {
                        emitText(key, suffix, existing, sink)
                        replay.messageTextDelivered(suffix, key)
                    }
                    else -> replay.messageUndelivered()
                }
            }
            messages.completed(checkNotNull(item), key)
        }
        return true
    }

    /** DR-77: a backend may close a function_call via output_item.done ALONE — no arguments.delta,
     *  no arguments.done. Harvest the completed item's `arguments` exactly as onArgs' .done branch
     *  does, so the client is not handed tool_use with empty input; closeOpenBlocks then validates. */
    private suspend fun maybeHarvestLateToolArgs(item: JsonObject?, oi: Int?, sink: WireSink) {
        if (item == null || oi == null) return
        if (JsonScalars.strOrEmpty(item["type"]) != "function_call") return
        val b = state.blocks[oi] ?: return
        // DR-134: the ITEM being a function_call says nothing about the BLOCK at this index. A text
        // block is built with sawDelta=false and only emitToolArgText ever flips it, so `!b.sawDelta`
        // is permanently true for one — without `b.tool` a text delta followed by an item-done
        // function_call at the SAME index harvested args straight into the open text block, and
        // closeOpenBlocks then skipped the CX-01 latch, grading a corrupt wire a clean Success. Third
        // site of the DR-108 law, and the only one reached with no output_item.added — so DR-107's
        // eviction never runs here and cannot cover it.
        if (b.tool && !b.sawDelta) emitToolArgText(b, JsonScalars.strOrEmpty(item["arguments"]), sink)
    }

    /** Evidence for the empty-turn line: what a completed message/reasoning item actually carried,
     *  since these can ride output_item.done with an EMPTY terminal output array. The bare type
     *  recorded at added-time is replaced with [ResponsesHarvest.describeItem]'s form. Evidence only. */
    private fun recordDoneDetail(item: JsonObject?) {
        if (item == null) return
        val type = JsonScalars.strOrEmpty(item["type"])
        if (type != "message" && type != "reasoning") return
        val detail = harvest.describeItem(item)
        val idx = state.streamedItemTypes.indexOfLast { it == type }
        if (idx >= 0) state.streamedItemTypes[idx] = detail.take(MAX_EVIDENCE_CHARS) else recordItem(detail)
    }

    /** Adds one item to that evidence, which the backend's own words fill, so its length and count are capped here.
     *  "…" ends a list that goes on. */
    private fun recordItem(words: String) {
        val recorded = state.streamedItemTypes
        when {
            recorded.size < MAX_EVIDENCE_ITEMS -> recorded.add(words.take(MAX_EVIDENCE_CHARS))
            recorded.size == MAX_EVIDENCE_ITEMS -> recorded.add("…")
        }
    }

    /** onItemDone's block-closing half: close both the tool/message block and any reasoning block at
     *  this output_index, and clear the salvage-open marker. */
    suspend fun closeOpenBlocks(oi: Int?, sink: WireSink) {
        if (oi == null) return
        execProgress.close(oi)
        state.removeBlock(oi)?.let { b ->
            // DR-77 (CX-01 completion): output_item.done can close a tool block without ever
            // passing the arguments.done handler — the only site that validated. Corrupt or
            // truncated args must latch on THIS path too, or the turn ends a clean Success
            // dispatching garbage. Same latch, same first-reason-wins.
            if (b.tool && state.toolArgsInvalid == null) {
                state.toolArgsInvalid = frames.invalidToolArgsReason(b.args.toString())
            }
            sink.closeBlock(b.index)
        }
        state.removeBlock(frames.reasoningKey(oi))?.let { sink.closeBlock(it.index) }
        state.toolSalvage.closedClean(oi)
    }

    /** tool_search_call capture. Deliberately does NOT touch hasToolUse/blocks/toolSalvage/
     *  turnToolIds — a search call opens no wire block and is not a tool dispatch. */
    fun captureToolSearch(item: JsonObject) {
        ResponsesToolSearchParse().parseToolSearchCall(item)?.let { state.toolSearches.add(it) }
    }

    suspend fun onTextDelta(evt: JsonObject, sink: WireSink) {
        val offered = JsonScalars.strOrEmpty(evt[DELTA])
        if (offered.isEmpty()) return
        val key = messages.index(JsonScalars.str(evt, "item_id"), JsonScalars.int(evt, OUTPUT_INDEX)) ?: 0
        val existing = state.blocks[key]
        // DR-108: an output_index does not cross block TYPES — a text delta aimed at an open
        // function_call block would emit text_delta INSIDE tool_use on the wire (protocol-
        // corrupt) and pollute the emittedText/textBuf honesty state. Dropped, the same fate as
        // the passthrough's PT-001 unmapped-index deltas.
        val mistargeted = existing != null && existing.tool
        if (mistargeted) return
        val delta = messages.delta(evt, key, offered)
        if (delta.isEmpty()) return
        if (outputToolName != null) {
            state.textBuf.append(delta) // Validated schema JSON becomes tool input at completion, not prose.
            state.nativePrefix?.bufferedDelta(key, delta)
        } else {
            emitText(key, delta, existing, sink)
            replay.textDelta(key, delta)
        }
    }

    suspend fun onTextDone(evt: JsonObject, sink: WireSink) {
        val offered = JsonScalars.strOrEmpty(evt["text"])
        if (offered.isEmpty()) return
        val key = messages.index(JsonScalars.str(evt, "item_id"), JsonScalars.int(evt, OUTPUT_INDEX)) ?: 0
        val existing = state.blocks[key]
        if (existing?.tool == true) return
        val contentIndex = JsonScalars.int(evt, "content_index") ?: 0
        val suffix = messages.completedPart(evt, key, contentIndex, offered)
        if (suffix.isEmpty()) return
        if (outputToolName != null) {
            state.textBuf.append(suffix)
            state.nativePrefix?.bufferedDelta(key, suffix)
            replay.messageUndelivered()
        } else {
            emitText(key, suffix, existing, sink)
            replay.textDelta(key, suffix)
        }
    }

    private suspend fun emitText(key: Int, delta: String, existing: BlockState?, sink: WireSink) {
        val b = existing ?: run {
            BlockState(sink.openText(), sawDelta = false).also { state.blocks[key] = it }
        }
        sink.textDelta(b.index, delta)
        state.textBuf.append(delta)
        state.emittedText = true
    }

    // tool args stream as input_json_delta on the SAME wire block index; the .done frame closes it.
    // When the backend sends complete args only on .done (no .delta frames — valid for small tools),
    // harvest `arguments` once before close so the client does not get tool_use with empty input {}.
    suspend fun onArgs(evt: JsonObject, sink: WireSink) {
        val oi = JsonScalars.int(evt, OUTPUT_INDEX) ?: return
        val b = state.blocks[oi] ?: return
        // DR-108 mirror: an args frame aimed at an open TEXT block would emit input_json_delta
        // inside a text block, and the .done shape would even CLOSE it through the args path.
        if (!b.tool) return
        if (JsonScalars.strOrEmpty(evt["type"]) == "response.function_call_arguments.done") {
            if (!b.sawDelta) emitToolArgText(b, JsonScalars.strOrEmpty(evt["arguments"]), sink)
            // CX-01: a backend can truncate arguments mid-string and STILL send .done — the block
            // would close as a Success carrying corrupt tool JSON that Claude Code then parses or
            // dispatches. Validate the accumulated buffer; an opened tool with zero args is equally
            // a malformed tool_use ({} for a tool that needed arguments). Latched, not thrown.
            if (state.toolArgsInvalid == null) state.toolArgsInvalid = frames.invalidToolArgsReason(b.args.toString())
            sink.closeBlock(b.index)
            state.removeBlock(oi)
            state.toolSalvage.closedClean(oi)
        } else {
            emitToolArgText(b, JsonScalars.strOrEmpty(evt[DELTA]), sink)
        }
    }

    // CX-01: stream a tool-arg chunk to the wire AND accumulate it (bounded) for the terminal parse.
    private suspend fun emitToolArgText(b: BlockState, text: String, sink: WireSink) {
        if (text.isEmpty()) return
        sink.inputJsonDelta(b.index, text)
        b.sawDelta = true
        state.bufferToolArgs(b, text)
    }
}
