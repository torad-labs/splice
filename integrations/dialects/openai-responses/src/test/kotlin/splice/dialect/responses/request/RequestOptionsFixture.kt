package splice.dialect.responses.request

import kotlinx.serialization.json.JsonObject
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.CacheKeyStrategy
import splice.dialect.responses.PromptCachePolicy
import splice.dialect.responses.ResponsesBackendQuirks
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesToolChanges
import splice.dialect.responses.ResponsesToolQuirks
import splice.dialect.responses.reasoning.InjectPriorReasoning

/** An OpenAI head's options on [model]: reasoning is not shown and none is replayed. */
internal fun openAiOptions(model: String = "gpt-4.1"): BuildOptions = BuildOptions(
    compact = false,
    models = ModelIds(original = "claude-openai--$model", upstream = model),
    reasoning = RequestedReasoning(effort = null, summary = null, display = ReasoningDisplay.OFF),
    handoff = ReasoningHandoff(replay = InjectPriorReasoning(false), decode = { null }),
)

/** The request a plain OpenAI head sends for the Anthropic request [body]. */
internal fun openAiRequest(body: String): JsonObject {
    val parsed = AnthropicParse.parseAnthropicBody(body)
    return ResponsesRequestBuilder(ResponsesQuirks(providerTag = "openai", lite = ResponsesLiteQuirks()))
        .build(parsed.typed, parsed.raw, openAiOptions("gpt-test")).req
}

/** A Codex head's options on [model]: high effort, a detailed summary shown, and no reasoning replayed. */
internal fun codexOptions(model: String): BuildOptions = BuildOptions(
    compact = false,
    models = ModelIds(original = "claude-codex--$model", upstream = model),
    reasoning = RequestedReasoning(effort = "high", summary = "detailed", display = ReasoningDisplay.TEXT),
    handoff = ReasoningHandoff(replay = InjectPriorReasoning(false), decode = { null }),
)

/** The request a head that calls an arrived tool through the caller, as Muse's does, sends for [body]. */
internal fun callerRequest(body: String): JsonObject {
    val parsed = AnthropicParse.parseAnthropicBody(body)
    val quirks = ResponsesQuirks(
        providerTag = "muse",
        lite = ResponsesLiteQuirks(),
        tools = ResponsesToolQuirks(toolChanges = ResponsesToolChanges.THROUGH_CALLER),
    )
    val options = BuildOptions(
        compact = false,
        models = ModelIds(original = "claude-muse--muse-wonder-full-1.0", upstream = "muse-wonder-full-1.0"),
        reasoning = RequestedReasoning(effort = null, summary = null, display = ReasoningDisplay.OFF),
        handoff = ReasoningHandoff(replay = InjectPriorReasoning(false), decode = { null }),
    )
    return ResponsesRequestBuilder(quirks).build(parsed.typed, parsed.raw, options).req
}

/** The made-up lite head whose cache keys and request bytes are pinned. */
internal object SyntheticHead {
    val quirks = ResponsesQuirks(
        providerTag = "synthetic",
        backend = ResponsesBackendQuirks(
            promptCache = PromptCachePolicy(key = CacheKeyStrategy.FIRST_MESSAGE_HASH),
            sendClientMetadata = true,
        ),
        lite = ResponsesLiteQuirks(responsesLiteModelRegex = Regex("gpt-6")),
    )
    val options = BuildOptions(
        compact = false,
        models = ModelIds(original = "synthetic", upstream = "gpt-6.1-sol"),
        reasoning = RequestedReasoning(effort = "high", summary = "detailed", display = ReasoningDisplay.TEXT),
        handoff = ReasoningHandoff(replay = InjectPriorReasoning(false), decode = { JsonObject(emptyMap()) }),
    )
}
