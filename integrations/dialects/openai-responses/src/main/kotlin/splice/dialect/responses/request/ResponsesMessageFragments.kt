package splice.dialect.responses.request

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.reasoning.ReasoningHistory
import splice.core.wire.AnthropicMessage
import splice.core.wire.AnthropicRequest
import splice.core.wire.DocumentBlock
import splice.core.wire.ImageBlock
import splice.core.wire.RedactedThinkingBlock
import splice.core.wire.TextBlock
import splice.core.wire.ThinkingBlock
import splice.core.wire.ToolResultBlock
import splice.core.wire.ToolUseBlock
import splice.core.wire.UnknownBlock
import splice.dialect.responses.ResponsesLiteShape
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.reasoning.ResolvedReasoning
import splice.dialect.responses.reasoning.ResponsesAssistantPhaseRecords
import splice.dialect.responses.reasoning.ResponsesHistoryInput
import splice.dialect.responses.reasoning.ResponsesHistoryMemo
import splice.dialect.responses.reasoning.ResponsesReasoningInject
import splice.dialect.responses.stream.LoopGuard
import splice.dialect.responses.tools.HistoryTools
import splice.upstream.ToolNameShortener
import splice.upstream.memory.FragmentContextKey
import splice.upstream.memory.MessageFragmentContext
import splice.upstream.memory.MessageFragments

/** The history position belongs to the exact transcript rendered by this walk. */
internal data class WalkedInput(val items: JsonArray, val history: ReasoningHistory)

/** Cache only the independent part of the walk; injection, declaration and prior-turn state stay live. */
internal class ResponsesMessageFragments(
    private val quirks: ResponsesQuirks,
    private val toolNames: ToolNameShortener,
) {
    private val fragments = MessageFragments()
    private val historyMemo = ResponsesHistoryMemo()
    private val records = ResponsesAssistantPhaseRecords()
    private val liteShape = ResponsesLiteShape(quirks)

    fun walk(
        body: AnthropicRequest,
        raw: JsonObject,
        opts: BuildOptions,
        historyTools: HistoryTools,
        reasoning: ResolvedReasoning,
    ): WalkedInput {
        val directives = if (quirks.roundTrip.loopGuard) LoopGuard.analyze(body.messages) else emptyMap()
        val inject = ResponsesReasoningInject(opts.handoff)
        val inputBuilder = ResponsesInputBuilder(
            quirks,
            directives,
            toolNames,
            historyTools,
            body.tools.associateByTo(mutableMapOf()) { it.name },
            inject,
            lite = liteShape.isLite(opts),
        )
        val context = context(body, raw, opts, directives, reasoning)
        // The same assistant message can precede a tool call on one turn but not the next.
        val assistantContext = listOf(false, true).map { follows ->
            context.with(buildJsonObject { put("future_assistant_tool_use", follows) })
        }
        val history = history(body, opts, inject)
        val boundaries = commentaryEnds(body.messages)
        val items = buildJsonArray {
            history?.inject(this)
            for ((index, msg) in body.messages.withIndex()) {
                val end = boundaries[index]
                if (!requiresLiveState(msg) && history?.advanceUnchanged(msg) != false) {
                    val key = phaseContext(context, assistantContext, msg, end == msg.content.size)
                    fragments.message(key, msg) {
                        buildJsonArray { inputBuilder.appendMessage(this, msg, end) }
                    }.forEach { add(it) }
                    history?.inject(this)
                } else {
                    inputBuilder.appendMessage(this, msg, end, history)
                }
            }
        }
        history?.promote()
        // After the walk, never inside it: a message's items are memoized per message (fragments), so a repeat can only
        // be recognized against what came before it in this request.
        return WalkedInput(
            ResponsesContextMessage.withoutRepeats(items),
            history?.cursor?.history ?: ReasoningHistory(),
        )
    }

    private fun history(
        body: AnthropicRequest,
        opts: BuildOptions,
        inject: ResponsesReasoningInject,
    ): ResponsesHistoryInput? {
        val retainReasoning = opts.handoff.replay.v || quirks.roundTrip.reasoningCache
        if (!retainReasoning && opts.sessionId.isNullOrEmpty()) return null
        val saved = opts.handoff.history()
        val phases = records.read(saved)
        if (!retainReasoning && phases.isEmpty()) return null
        return ResponsesHistoryInput(inject, records.reasoningOnly(saved), phases, body.messages, historyMemo.walk())
    }

    /** Tool calls, decrypted reasoning and source tool references depend on this request's live state. */
    private fun requiresLiveState(message: AnthropicMessage): Boolean = message.content.any { block ->
        when (block) {
            is ToolUseBlock, is RedactedThinkingBlock -> true
            is ToolResultBlock -> block.content.any { it is UnknownBlock && it.loadedTool != null }
            is UnknownBlock -> block.type == SOURCE_TOOL_ADDITION || block.type == SOURCE_TOOL_REMOVAL
            is TextBlock, is ImageBlock, is DocumentBlock, is ThinkingBlock -> false
        }
    }

    /** Phase inference reads the adjacent assistant messages, so its cache identity must as well. */
    private fun phaseContext(
        context: FragmentContextKey,
        assistantContext: List<FragmentContextKey>,
        message: AnthropicMessage,
        futureAssistantToolUse: Boolean,
    ): FragmentContextKey {
        if (message.role != ROLE_ASSISTANT) return context
        return assistantContext[if (futureAssistantToolUse) 1 else 0]
    }

    /** Text before the last call in an assistant run is commentary. A call in a later split message
     *  makes the entire message commentary; otherwise only the local last call matters. */
    private fun commentaryEnds(messages: List<AnthropicMessage>): IntArray {
        val ends = IntArray(messages.size)
        var laterCall = false
        for (index in messages.indices.reversed()) {
            val message = messages[index]
            if (message.role != ROLE_ASSISTANT) {
                laterCall = false
            } else {
                ends[index] = if (laterCall) {
                    message.content.size
                } else {
                    message.content.indexOfLast { it is ToolUseBlock }
                }
                laterCall = ends[index] >= 0
            }
        }
        return ends
    }

    private fun context(
        body: AnthropicRequest,
        raw: JsonObject,
        opts: BuildOptions,
        directives: Map<String, String>,
        reasoning: ResolvedReasoning,
    ): FragmentContextKey = MessageFragmentContext.key(
        buildJsonObject {
            put("request", MessageFragmentContext.of(body, raw))
            put("original_model", opts.models.original)
            put("upstream_model", opts.models.upstream)
            reasoning.effort?.let { put("effort", it) }
            reasoning.sentSummary?.let { put("summary", it) }
            put("display", opts.reasoning.display.toString())
            put("replay_reasoning", opts.handoff.replay.v)
            put("include_encrypted", opts.handoff.includeEncrypted.v)
            put("tool_surface_open", opts.toolSurfaceOpen)
            opts.sessionId?.let { put("session_id", it) }
            put("loop_guard", JsonObject(directives.mapValues { JsonPrimitive(it.value) }))
        },
    )
}
