// PORT-OF: splice/core/topology/Topology.kt (QuirksConfig, ToolSurfaceConfig) @ a941c17 —
// invariants unchanged: every declaration, every default and every @SerialName byte-for-byte, so
// this is still one `[providers.X.quirks]` table decoded by the same Toml call and reached through
// ProviderConfig.quirks. Split out 2026-08-18 (HD-25).
//
// WHY IT IS NOT PART OF THE TOPOLOGY GRAPH: Topology.kt never READS a quirk. The only occurrences
// there were the `quirks` field declaration and these two type declarations; the schema invariants
// that keep the rest of that file together (HeadConfig.provider being a key into Topology.providers,
// catalogFor joining provider models with the head's discoveryPrefix) touch nothing here. The real
// consumer is app/provider/QuirksOverlay.kt, one module up.
//
// WHY IT STILL LIVES IN :core.topology rather than a dialect module: the semantic owner of a quirk
// is arguably the dialect that honours it, but the module direction law makes that impossible —
// :core depends on nothing (splice.module-law.gradle.kts), so a type :core's own ProviderConfig
// holds as a field cannot be moved into :dialect-*. Package placement here is a floor, not a
// preference.
package splice.core.topology

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// why: the heap one script is given when code_mode_heap is unset.
public const val CODE_MODE_HEAP_MB: Int = 512

// why: the budget for all scripts when code_mode_memory_mb is unset.
public const val CODE_MODE_MEMORY_MB: Long = 24_576

// why: protocol buffers, native metadata and thread stacks of the host process.
public const val CODE_MODE_HOST_RESERVE_MB: Long = 128

// why: one script is charged its heap and one more heap-sized collection or copy allocation.
public const val CODE_MODE_HEAPS_PER_CELL: Long = 2

// why: native metadata and execution stacks of one script, outside its heap.
public const val CODE_MODE_CELL_RESERVE_MB: Long = 64

/** The finite quirk surface of the openai dialects — everything a vendor varies without code. */
@Serializable
public data class QuirksConfig(
    /** store, cache_key, summary_field and tool_choice are NULLABLE overlays like every other quirk here: absent
     *  keeps the provider's own profile. They were non-null with a literal default, which the overlay could not tell
     *  from a written value, so a table that left them out replaced Grok's session-id cache key and Grok's and Muse's
     *  tool_choice with the dialect's generic answer (config audit, Nov 2026). */
    val store: Boolean? = null,
    /** ChatGPT-Account-ID on a ChatGPT sign-in head. Absent sends it, as codex-rs always does (fix 4 of the Oct 27
     *  Responses fixes: setup writes no quirks, so its heads went without it); `false` keeps it off. */
    @SerialName("account_id_header") val accountIdHeader: Boolean? = null,
    @SerialName("cache_key") val cacheKey: String? = null,
    @SerialName("summary_field") val summaryField: Boolean? = null,
    /** RETIRED 2026-09-05 (operator law): a compaction is built exactly like a turn and inherits
     *  the session's model and effort — any pin moves the reasoning off the session's and the
     *  backend's prompt cache misses the whole transcript on the most expensive turn class there
     *  is. The key is still parsed so a config that sets it fails LOUDLY at load (init below)
     *  instead of being ignored in silence. */
    @SerialName("compact_effort") val compactEffort: String? = null,
    @SerialName("tool_choice") val toolChoice: Boolean? = null,
    /** openai-responses only: the gateway-held reasoning cache for tool round-trips (RC-5,
     *  2026-07-24). NULLABLE like every overlay knob — absent keeps the provider's own default
     *  (codex: on; grok: off — xai returns no envelopes), so the overlay can't stomp it. False
     *  restores the pre-cache behavior (per-tool-result amnesia). */
    @SerialName("reasoning_cache") val reasoningCache: Boolean? = null,
    /** openai-responses only: the VALUE sent for parallel_tool_calls on responses-lite turns (the
     *  field always rides; a lite request without it 400s). NULLABLE overlay like reasoning_cache —
     *  absent keeps the provider's own default (false). true was tried live on 2026-09-20 and the ChatGPT
     *  lite backend refused every turn with 400 "X-OpenAI-Internal-Codex-Responses-Lite requires `parallel_tool_calls` to be false"; leave it
     *  unset for that provider. Batching on lite turns comes from code mode (exec). */
    @SerialName("parallel_tool_calls") val parallelToolCalls: Boolean? = null,
    /** openai-responses only: serve rounds over the Responses WebSocket with previous_response_id
     *  chaining (ws-transport). NULLABLE overlay — absent keeps the provider default (false), so
     *  the feature is invisible until an operator opts in. Any failure degrades to the SSE path. */
    @SerialName("websocket") val webSocket: Boolean? = null,
    /** openai-responses only: send a native-style `generate:false` prefix request before the first
     *  code-mode WebSocket generation, so the subsequent response can use previous_response_id.
     *  NULLABLE overlay; absent keeps the provider's own default. This never enables WebSockets. */
    @SerialName("websocket_prefill") val webSocketPrefill: Boolean? = null,
    /** openai-responses only: stream_options.reasoning_summary_delivery. NULLABLE overlay — absent
     *  keeps the provider default (codex: "sequential_cutoff"); "off" omits the field, which is
     *  codex-rs's own default (its ConcurrentReasoningSummaries flag is off). On gpt-6.1-sol the cutoff
     *  mode returned 161 of 165 reasoning summaries empty (2026-10-01), so the head showed nothing for
     *  the whole reasoning phase. */
    @SerialName("summary_delivery") val summaryDelivery: SummaryDelivery? = null,
    /** ChatGPT responses only: splice-owned JavaScript bridge. Absent = on for that shape (0.4.0). */
    @SerialName("code_mode") val codeMode: Boolean? = null,
    /** Native code-mode admission: up to four live cells per worker budget, subject to the memory budget.
     *  NULLABLE overlay — absent keeps the code default (6). */
    @SerialName("code_mode_workers") val codeModeWorkers: Int? = null,
    /** RETIRED 2026-10-24: the old worker accepted this compatibility hint without enforcing a script deadline.
     *  Native cells use exec/wait observation budgets and keep running after a yield. Reject an explicitly retained
     *  value with a migration instruction rather than quietly ignoring it or terminating valid timers. */
    @SerialName("code_mode_timeout_ms") val codeModeTimeoutMs: Long? = null,
    /** Native code-mode only: each JavaScript cell's heap cap, in MiB. NULLABLE overlay — absent keeps
     *  the code default (512). */
    @SerialName("code_mode_heap") val codeModeHeapMb: Int? = null,
    /** Head-wide host/guest/collector memory reservation in MiB. Absent keeps the 24 GiB admission budget. */
    @SerialName("code_mode_memory_mb") val codeModeMemoryMb: Long? = null,
    /** ChatGPT responses only (the Claudex shape): upstream model ids offered the code-mode runner IN ADDITION to those the
     *  backend marks `tool_mode = "code_mode_only"` (V4-441). Absent adds none; a `[Nk|Nm]` context suffix on
     *  the routed model is ignored when matching. */
    @SerialName("code_mode_models") val codeModeModels: List<String>? = null,
    /** zstd-compress upstream request bodies (CX-03). NULLABLE overlay — absent keeps the
     *  provider default (false: plaintext). Proven ONLY for ChatGPT, by codex-cli 0.145.0 itself
     *  (content-encoding: zstd, 2.7x measured); xAI 400d on a compressed body 2026-07-18, so this
     *  is opt-in per provider and never a global default. */
    @SerialName("zstd_request_body") val zstdRequestBody: Boolean? = null,
    /** openai-chat only: emit reasoning_effort/reasoning fields (DeepSeek/xAI/OpenRouter-style
     *  backends read them). null keeps the provider's own default (true); set false for strict
     *  OpenAI-compatible vendors (Fireworks — issue #21) that 400 on unrecognized fields. */
    @SerialName("reasoning_effort") val reasoningEffort: Boolean? = null,
    /** openai-chat only: explicit client effort mapped to the provider vocabulary. Absent keeps budget tiers. */
    @SerialName("chat_effort_vocabulary") val chatEffortVocabulary: ChatEffortVocabularyConfig? = null,
    /** openai-chat only: send stream_options.include_usage, so the stream ends with a usage frame.
     *  null keeps the provider's own default — ON for a LOCAL runtime (V4-163) and for grok-oauth,
     *  OFF for every other vendor, whose tolerance for extra fields is unknown. Without the frame a
     *  head reports zero tokens per turn, Claude Code never reaches its auto-compact threshold, and
     *  the session runs into the context wall instead. Set false for a local runtime that refuses
     *  the field, true for a hosted vendor that accepts it. */
    @SerialName("stream_usage") val streamUsage: Boolean? = null,
    /** Replay prior assistant thinking as reasoning_content on translated Chat requests. */
    @SerialName("replay_reasoning") val replayReasoning: Boolean? = null,
    /** openai-chat only, for a llama-server runtime: keep each conversation on one server slot by
     *  sending id_slot (V4-165). llama-server picks slots by prompt similarity and skips empty ones,
     *  so a new session sharing the ~30K Claude Code preamble takes an idle conversation's slot and
     *  that conversation re-prefills from zero. null/false = off (id_slot is llama.cpp's own field;
     *  other runtimes have no slots to pin). */
    @SerialName("slot_affinity") val slotAffinity: Boolean? = null,
    /** openai-responses only: the deferred tool surface (tool_search) for responses-lite turns.
     *  ABSENT TABLE = feature off — the nullable-overlay idiom of [reasoningCache] above. */
    @SerialName("tool_surface") val toolSurface: ToolSurfaceConfig? = null,
    // ── anthropic-passthrough only ────────────────────────────────────────────────────────────
    // The dialect forwards the client's bytes faithfully by DEFAULT; each knob below opts into one
    // vendor deformation (campaign claude-head). NULLABLE like every overlay knob here — absent
    // keeps the head's BASE profile (neutral for a plain api-key/client head, Kimi's deformation
    // set for a kimi-oauth head), so a splice.toml written before these existed keeps working.
    // Kimi's example entry declares them explicitly anyway, as documentation.
    /** Rewrite tool `input_schema` into Moonshot-Flavored JSON Schema (and drop `strict` / invent an
     *  empty `description`). Leave OFF for an upstream that accepts full JSON Schema: the sanitizer
     *  discards `format`, `prefixItems`, `$ref` siblings and tuple `items`, changing tool semantics. */
    @SerialName("mfjs") val mfjs: Boolean? = null,
    /** Content-block types the upstream accepts; every other block is DROPPED. ABSENT = every block
     *  rides. Kimi's list comes from its own 400 and excludes `redacted_thinking`, which a client
     *  round-trips — dropping it corrupts the thinking chain. */
    @SerialName("block_allowlist") val blockAllowlist: List<String>? = null,
    /** Deep-strip every `cache_control` marker. Against an upstream WITH prompt caching this is a
     *  silent cold read on every turn (no error, just cost), so it stays opt-in. */
    @SerialName("strip_cache_control") val stripCacheControl: Boolean? = null,
    /** Synthesize ONE thinking-block signature when the upstream sent none. Required for Kimi (never
     *  signs; Claude Code discards unsigned thinking blocks), WRONG for an upstream that verifies. */
    @SerialName("synthesize_signatures") val synthesizeSignatures: Boolean? = null,
    /** Remap Anthropic thinking config into Kimi's adaptive-thinking + output_config.effort ladder.
     *  OFF forwards the client's `thinking` verbatim and leaves `output_config` to the client. */
    @SerialName("map_thinking_adaptive") val mapThinkingAdaptive: Boolean? = null,
    /** Drop temperature/top_p/top_k when a live probe shows the endpoint rejects them. Read by the passthrough and
     *  chat dialects; a chat request never carries top_k. */
    @SerialName("strip_sampling_params") val stripSamplingParams: Boolean? = null,
    /** V4-41: may a mid-stream re-anchor resume this upstream by APPENDING the salvaged answer as a
     *  trailing assistant message? A VENDOR FACT, so it is measured per provider and never assumed:
     *  deepseek and kimi continue from such a prefill (probed 2026-09-16), while muse 400s on it
     *  outright — "assistant prefill is not supported by this server" — which would turn a retryable
     *  overloaded_error into an invalid_request_error the client will NOT retry. ABSENT = off, so an
     *  unmeasured vendor keeps exactly today's behaviour (the whole-stream restart still applies when
     *  nothing visible was salvaged) and measurement is what earns the upgrade. */
    @SerialName("reanchor_prefill") val reanchorPrefill: Boolean? = null,
    /** Cap a forwarded tool name with the shared upstream ToolNameShortener. Muse's Responses arm
     *  defaults to 64 because api.meta.ai rejects longer names (V4-32); other Responses providers
     *  leave it off. The passthrough dialect retains its nullable overlay for vendor profiles.
     *  Absent keeps the provider's base value; an explicit value overrides Muse's built-in cap. */
    @SerialName("tool_name_cap") val toolNameCap: Int? = null,
    /** API-key Responses only. Absent preserves the profile selection of pre-existing tables. */
    @SerialName("responses_profile") val responsesProfile: ApiKeyResponsesProfile? = null,
) {
    /** Retired. Read only so [RetiredRelays] can name a first-generation LAN relay at boot. */
    @SerialName("forward_client_identity")
    public var forwardClientIdentity: Boolean = false
        private set

    /** Wire compatibility only. The published 0.3.2 example used this key; rejecting it blocked upgrades.
     *  Responses providers apply their own ceilings, so the decoded value never enters the runtime policy. */
    @SerialName("effort_ceiling")
    public var effortCeiling: String? = null
        private set

    /** An explicit false disables the runner. Absent keeps the auth/dialect shape's default. */
    internal fun codeModeEnabled(default: Boolean): Boolean = codeMode ?: default

    init {
        if (codeModeTimeoutMs != null) {
            throw TopologyRuleViolation(
                "code_mode_timeout_ms",
                "[providers.*.quirks] code_mode_timeout_ms is retired: remove the key; native code-mode cells use " +
                    "@exec yield_time_ms and wait observation budgets, which never cancel a running script",
            )
        }
        if (codeModeMemoryMb != null && codeModeMemoryMb <= 0) {
            throw TopologyRuleViolation(
                "code_mode_memory_mb",
                "[providers.*.quirks] code_mode_memory_mb must be positive",
            )
        }
        if (codeModeWorkers != null && codeModeWorkers <= 0) {
            throw TopologyRuleViolation("code_mode_workers", "[providers.*.quirks] code_mode_workers must be positive")
        }
        if (codeModeHeapMb != null && codeModeHeapMb <= 0) {
            throw TopologyRuleViolation("code_mode_heap", "[providers.*.quirks] code_mode_heap must be positive")
        }
        val heapMb = codeModeHeapMb ?: CODE_MODE_HEAP_MB
        val smallestMb = CODE_MODE_HOST_RESERVE_MB + CODE_MODE_HEAPS_PER_CELL * heapMb + CODE_MODE_CELL_RESERVE_MB
        if ((codeModeMemoryMb ?: CODE_MODE_MEMORY_MB) < smallestMb) {
            throw TopologyRuleViolation(
                if (codeModeMemoryMb != null) "code_mode_memory_mb" else "code_mode_heap",
                "[providers.*.quirks] code mode cannot run any script: code_mode_heap = $heapMb needs " +
                    "code_mode_memory_mb of at least $smallestMb",
            )
        }
        if (compactEffort != null) {
            throw TopologyRuleViolation(
                "compact_effort",
                "[providers.*.quirks] compact_effort is retired: a compaction is built exactly like a turn and " +
                    "inherits the session's model and effort (any pin misses the prompt cache on the whole " +
                    "transcript); remove the key",
            )
        }
    }
}

/** openai-responses only: the deferred tool surface (tool_search) for responses-lite turns.
 *  ABSENT TABLE = feature off — the nullable-overlay idiom of [QuirksConfig.reasoningCache]. */
@Serializable
public data class ToolSurfaceConfig(
    val enabled: Boolean = true,
    @SerialName("defer_prefixes") val deferPrefixes: List<String> = listOf("mcp__"),
    val defer: List<String> = emptyList(),
    val eager: List<String> = emptyList(),
    @SerialName("min_deferred") val minDeferred: Int = 8,
    @SerialName("search_limit") val searchLimit: Int = 8,
    @SerialName("search_rounds") val searchRounds: Int = 3,
)

/** A rule a decoded table breaks, raised from its own init. [key] is the setting's TOML name, so a config read can
 *  point at its line, and the message is splice's own sentence, which never quotes the value written: a read
 *  withholds the parser's text because that text can (Oct 22: a rejected quirk reached a 0.3.2 upgrade as "the file
 *  cannot be decoded", naming neither the key nor the fix). */
public class TopologyRuleViolation(public val key: String, message: String) : IllegalArgumentException(message)
