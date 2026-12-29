// NEW: (no Node source — the one genuinely-new translator): Anthropic Messages → OpenAI Chat
// Completions request. This dialect covers Ollama / OpenRouter / LM Studio / DeepSeek and any
// OpenAI-compatible endpoint (the "new vendor = pure TOML, zero Kotlin" goal). Differs from the
// Responses dialect: `messages` (role/content) not `input` items; tool_calls not function_call;
// max_tokens IS honored (unlike the ChatGPT backend); reasoning is a plain field where supported.
package splice.dialect.chat

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ReasoningDisplayNow
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.wire.AnthropicRequest
import splice.upstream.memory.MessageFragmentContext
import splice.upstream.sse.RequestedStops

public class ChatRequestBuilder(
    private val quirks: ChatQuirks,
    private val showReasoning: ReasoningDisplayNow = ReasoningDisplayNow { ReasoningDisplay.TEXT },
    /** V4-165: null unless the provider opted into slot_affinity — and then only llama-server reads it. */
    private val affinity: SlotAffinity? = null,
) {
    private val wire = ChatWireMapper(quirks)
    private val assembler = ChatRequestAssembler(quirks, ChatToolInput())
    private val effortTiers = ChatEffortTiers(quirks.reasoning.xhighModels)
    private val toolChanges = ChatToolChanges()

    public fun build(
        body: AnthropicRequest,
        upstreamModel: String,
        compact: Boolean,
        sessionId: String? = null,
        raw: JsonObject = JsonObject(emptyMap()),
    ): BuiltChatRequest {
        // A compact turn is built EXACTLY like any other turn (2026-09-05, operator law): same
        // system, same tools, same tool_choice, same effort. Every compact-only reshaping this
        // builder used to do (directive appended to the system message, tools stripped) moved the
        // backend's prompt-cache prefix from token zero, so every compaction read the whole
        // transcript cold. `compact` reaches TurnMeta for the response side only.
        // The tools the conversation holds now: no Chat message carries Claude Code's tool changes, so the list does.
        val listed = body.copy(tools = toolChanges.current(body))
        val emitTools = quirks.capabilities.supportsTools && listed.tools.isNotEmpty()
        val effort = quirks.reasoning.effortVocabulary?.effort(raw, upstreamModel)
            ?: effortTiers.chatReasoningEffort(body, upstreamModel, raw)
        val context = MessageFragmentContext.key(
            buildJsonObject {
                put("request", MessageFragmentContext.of(body, raw))
                put("upstream_model", upstreamModel)
                put("effort", effort)
            },
        )
        val messages = wire.messagesArray(body.system, body, context)
        // TIER-1 (#924): the request is a CLOSED ChatRequest DTO (see chatRequestObject) — a knob
        // that doesn't belong can't be added without a field.
        val cacheKey = quirks.sessionCacheKeyPrefix?.let { prefix -> sessionId?.let { "$prefix:$it" } }
        val lease = affinity?.let { it.lease(it.conversationOf(sessionId, messages)) }
        return endingOnFailure(lease) {
            val knobs = ChatKnobs(effort, cacheKey, lease?.slot, raw)
            val req = assembler.chatRequestObject(upstreamModel, messages, emitTools, listed, knobs)
            val meta = TurnMeta(
                compact = compact,
                reasoning = TurnReasoning(
                    showReasoning = showReasoning(),
                    effort = effort,
                    summary = "detailed",
                    budgetTokens = body.thinking?.budgetTokens,
                ),
                route = TurnRoute(
                    stream = body.stream,
                    originalModel = body.model,
                    upstreamModel = upstreamModel,
                    clientMaxTokens = body.maxTokens?.takeIf { it > 0 },
                    stopSequences = RequestedStops().of(raw),
                ),
            )
            BuiltChatRequest(req, meta, lease)
        }
    }

    /** [lease] ends here unless [build] returns: only a built turn has an end that releases it (BuiltTurn.onEnd). */
    private inline fun endingOnFailure(lease: SlotLease?, build: () -> BuiltChatRequest): BuiltChatRequest {
        var built = false
        try {
            return build().also { built = true }
        } finally {
            if (!built) lease?.end()
        }
    }
}
