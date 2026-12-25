// NEW: the CLOSED typed Chat Completions request (#924 Phase 2, tier-1). Same rationale as
// ResponsesRequest: every fixed field the backend accepts is a NAMED property, so a knob that
// doesn't belong (stream_options on backends that 400 on it, logprobs, n, frequency_penalty, …)
// cannot be added without a field — a reviewable type change. The ONE field a fixed DTO can't name
// is max_tokens: its KEY is vendor-dynamic (max_tokens vs max_completion_tokens), so
// ChatRequestBuilder injects it by name after serializing this closed set. No `extras`; arbitrary
// client keys are forwarded only by PassthroughRequestBuilder, never through this closed dialect.
package splice.dialect.chat

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
internal data class ChatRequest(
    val model: String,
    val messages: JsonArray,
    val stream: Boolean,
    val tools: JsonArray? = null,
    /** OpenAI chat tool_choice: "auto" | "none" | "required" | {"type":"function","function":{name}}. */
    @SerialName("tool_choice") val toolChoice: JsonElement? = null,
    /** false only when the client sent disable_parallel_tool_use: true; null = omitted, the backend's default. */
    @SerialName("parallel_tool_calls") val parallelToolCalls: Boolean? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    val reasoning: JsonObject? = null,
    /** Session-pinned server-side prompt cache (xAI honors it on /chat/completions: 135k tokens
     *  at 1.7-2.8s TTFB, 99.97% cached — probed 2026-07-19; same knob kimi-cli sends). */
    @SerialName("prompt_cache_key") val promptCacheKey: String? = null,
    /** {"include_usage": true} — without it xAI's chat stream carries NO usage frame at all
     *  (the in_tokens=0 blindness of the 2026-07-18 chat-dialect attempt). */
    @SerialName("stream_options") val streamOptions: JsonObject? = null,
    /** V4-165: llama-server's slot override — the conversation's own slot (see SlotAffinity). Null
     *  = omitted, which is every request of every head without slot_affinity. */
    @SerialName(ID_SLOT_FIELD) val idSlot: Int? = null,
    /** The client's own sampling values, as it wrote them; null = omitted, the backend's default. */
    val temperature: JsonElement? = null,
    @SerialName("top_p") val topP: JsonElement? = null,
    /** {"type":"json_schema","json_schema":{name,schema}} for a client that asked for one (see [ChatOutputFormat]). */
    @SerialName("response_format") val responseFormat: JsonObject? = null,
)

/** V4-166: [ChatRequest.idSlot]'s wire name — a routing field, left out of a request's identity. */
public const val ID_SLOT_FIELD: String = "id_slot"

// explicitNulls=false: null optionals (tools, reasoning_effort, reasoning) are omitted, exactly like
// the builder's conditional puts.
internal val chatRequestJson: Json = Json { explicitNulls = false }
