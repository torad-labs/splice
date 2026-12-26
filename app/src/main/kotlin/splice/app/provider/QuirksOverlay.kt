// PORT-OF: splice/app/Daemon.kt (HeadBuildInputs.chatQuirks/toolDeferralPolicy,
// ProviderAssembly.responsesQuirks, PassthroughAssembly.passthroughQuirks) @ ed5c868 — invariants
// unchanged: these five are one job under three spellings — each maps a head's TOML
// [providers.*.quirks] onto its dialect's base quirk profile — and collecting them here is what
// lets every provider arm stop importing a dialect package just to build its quirks.
package splice.app.provider

import splice.core.config.SpliceConfig
import splice.core.topology.ChatEffortVocabularyConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.QuirksConfig
import splice.core.topology.SummaryDelivery
import splice.core.topology.ToolSurfaceConfig
import splice.dialect.anthropic.PassthroughQuirks
import splice.dialect.anthropic.PassthroughRequestQuirks
import splice.dialect.chat.ChatEffortVocabulary
import splice.dialect.chat.ChatQuirks
import splice.dialect.chat.ChatReasoningQuirks
import splice.dialect.responses.CacheKeyStrategy
import splice.dialect.responses.ResponsesBackendQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.tools.ToolDeferralPolicy
import splice.dialect.responses.tools.ToolSearchMode
import splice.provider.grok.GrokQuirks

private const val MIN_TOOL_SURFACE_FLOOR = 1
private const val MAX_TOOL_SEARCH_LIMIT = 50
private const val MAX_TOOL_SEARCH_ROUNDS = 5

/**
 * Declared TOML -> effective dialect quirk profile, for all three dialects. Every member is a pure
 * function of its arguments, which is why they lived scattered across HeadBuildInputs,
 * ProviderAssembly and PassthroughAssembly before the decomposition gave them one owner.
 */
internal class QuirksOverlay {

    /** Resolve each setting against the original profile. Only a missing value inherits; false and off win.
     *  The provider's effort vocabulary and schema policy are not cache settings and stay on the profile. */
    internal fun responsesQuirks(
        providerCfg: ProviderConfig,
        base: ResponsesQuirks,
        cfg: SpliceConfig,
    ): ResponsesQuirks {
        val quirks = providerCfg.quirks
        return base.copy(
            backend = responsesBackend(quirks, base.backend, cfg),
            lite = base.lite.copy(
                liteParallelToolCalls = quirks.parallelToolCalls ?: base.lite.liteParallelToolCalls,
            ),
            reasoning = base.reasoning.copy(
                supportsSummary = quirks.summaryField ?: base.reasoning.supportsSummary,
                summaryDelivery = summaryDeliveryWire(quirks.summaryDelivery, base.reasoning.summaryDelivery),
            ),
            tools = base.tools.copy(
                emitToolChoice = quirks.toolChoice ?: base.tools.emitToolChoice,
                toolSurface = toolDeferralPolicy(quirks.toolSurface, cfg.toolSurfaceOff, base.tools.toolSurface),
            ),
            roundTrip = base.roundTrip.copy(reasoningCache = quirks.reasoningCache ?: base.roundTrip.reasoningCache),
            request = base.request.copy(textVerbosity = cfg.verbosity ?: base.request.textVerbosity),
        )
    }

    private fun responsesBackend(
        quirks: QuirksConfig,
        base: ResponsesBackendQuirks,
        cfg: SpliceConfig,
    ): ResponsesBackendQuirks = base.copy(
        store = quirks.store ?: base.store,
        promptCache = base.promptCache.copy(
            key = when (quirks.cacheKey) {
                "session-id" -> CacheKeyStrategy.SESSION_ID
                "off" -> CacheKeyStrategy.OFF
                "first-message-hash" -> CacheKeyStrategy.FIRST_MESSAGE_HASH
                else -> base.promptCache.key
            },
        ),
        webSocket = quirks.webSocket ?: base.webSocket,
        webSocketPrefill = quirks.webSocketPrefill ?: base.webSocketPrefill,
        webSocketIdleCloseMs = cfg.wsIdleCloseMs,
        webSocketMaxAgeMs = cfg.wsMaxAgeMs,
    )

    /** summary_delivery: absent keeps the provider default, `off` omits the field, a mode is sent as
     *  written. Exhaustive, so a mode added to [SummaryDelivery] cannot reach the wire unmapped. */
    private fun summaryDeliveryWire(delivery: SummaryDelivery?, providerDefault: String?): String? = when (delivery) {
        null -> providerDefault
        SummaryDelivery.OFF -> null
        SummaryDelivery.SEQUENTIAL_CUTOFF -> delivery.wire
    }

    /**
     * The chat dialect's base profile, chosen by AUTH KIND, with the head's TOML overlaid.
     *
     * This lived inline inside [ChatArm.chatProvider] until DR-155 gave it a VENDOR FACT worth
     * pinning — xAI's minimum image edge — and a fact is only pinned if a test can reach it. It
     * could not: the enclosing function also constructs an auth provider and starts a token
     * prefetch, so asserting one field meant standing up half a daemon. It belongs here anyway;
     * this class's own KDoc has claimed "all three dialects" since the decomposition and chat was
     * the missing third.
     *
     * grok-oauth is the ONLY profile carrying a floor, because xAI is the only vendor observed
     * enforcing one. An unregistered api-key vendor on this same dialect keeps null and therefore
     * never decodes an outbound image at all.
     */
    internal fun chatQuirks(providerCfg: ProviderConfig, key: String, label: String): ChatQuirks {
        // grok-oauth rides session-pinned prompt caching + opt-in usage frames (probed 2026-07-19:
        // 135k tokens, 1.7-2.8s TTFB, 99.97% cached — the two gaps that sank the 07-18 chat-dialect
        // attempt). Unknown api-key vendors keep the bare quirks.
        // xhigh is model-gated (grok-4.6+), not auth-kind-gated: an OpenRouter chat head on a grok
        // model must keep sending xhigh. The regex lives on GrokQuirks; unknown model ids never match.
        val base = if (providerCfg.auth.kind == GROK_OAUTH) {
            GrokChatQuirks().profile(key, label)
        } else {
            ChatQuirks(
                providerTag = key,
                reasoning = ChatReasoningQuirks(
                    xhighModels = GrokQuirks().xhighModels(),
                ),
            )
        }
        // V4-163: a LOCAL runtime asks for usage frames by default. Usage is opt-in on this dialect
        // (stream_options.include_usage), and a head that never asks reports zero tokens per turn,
        // so Claude Code never reaches its auto-compact threshold and the session hits the context
        // wall. llama.cpp, Ollama, vLLM and LM Studio all answer the field; a hosted vendor of
        // unknown tolerance still gets nothing, because strict ones 400 on unrecognized
        // stream_options members. TOML wins over both, and null keeps the base — which is what
        // leaves grok-oauth's own `true` and every other head's request bytes untouched.
        // custom-provider (issue #680): a team's own gateway on command auth asks too. It serves the team's people on
        // the door, whose sessions compact on the counts it reports, and a team that publishes a splice definition
        // answers the field; one that refuses it sets stream_usage = false.
        val usage = providerCfg.quirks.streamUsage ?: true.takeIf { providerCfg.isLocal || providerCfg.auth.isCommand }
        // A self-served runtime gets each earlier turn's reasoning back: its template renders it
        // in that turn's think block. A hosted vendor keeps its bytes, since some refuse reasoning_content in input.
        val replay = providerCfg.quirks.replayReasoning ?: true.takeIf { providerCfg.isLocal }
        val configuredVocabulary: ChatEffortVocabularyConfig? = providerCfg.quirks.chatEffortVocabulary
        val vocabulary = configuredVocabulary?.let {
            ChatEffortVocabulary(it.default, it.normalizedLevels(), it.modelPattern?.let(::Regex))
        }
        val overlaid = base.withReasoningEffortToml(providerCfg.quirks.reasoningEffort).withStreamUsageToml(usage)
            .withReplayReasoning(replay)
        return overlaid.copy(
            capabilities = overlaid.capabilities.copy(
                supportsSampling = providerCfg.quirks.stripSamplingParams?.not()
                    ?: overlaid.capabilities.supportsSampling,
            ),
            reasoning = overlaid.reasoning.copy(effortVocabulary = vocabulary ?: base.reasoning.effortVocabulary),
        )
    }

    /** Overlay the head's TOML [providers.*.quirks] onto a passthrough head's BASE quirk profile.
     *  Absent (null) keeps the base, which is what makes a splice.toml written before these knobs
     *  existed keep serving a kimi head unchanged; an explicitly-set knob wins. Same shape as
     *  [responsesQuirks], and the mapping lives HERE, at the assembly point, so the
     *  dialect never imports a topology config type. */
    internal fun passthroughQuirks(providerCfg: ProviderConfig, base: PassthroughQuirks): PassthroughQuirks =
        base.copy(
            thinking = base.thinking.copy(
                mapThinkingToAdaptive = providerCfg.quirks.mapThinkingAdaptive ?: base.thinking.mapThinkingToAdaptive,
                synthesizeSignatures = providerCfg.quirks.synthesizeSignatures ?: base.thinking.synthesizeSignatures,
            ),
            request = requestQuirks(providerCfg, base),
            reanchorPrefill = providerCfg.quirks.reanchorPrefill ?: base.reanchorPrefill,
        )

    /** The request-shaping half of [passthroughQuirks], split out so each stays under the complexity ceiling. */
    private fun requestQuirks(providerCfg: ProviderConfig, base: PassthroughQuirks): PassthroughRequestQuirks =
        base.request.copy(
            stripSamplingParams = providerCfg.quirks.stripSamplingParams ?: base.request.stripSamplingParams,
            mfjsSanitize = providerCfg.quirks.mfjs ?: base.request.mfjsSanitize,
            // Absent (null) keeps the base. Empty (`block_allowlist = []`) is the ONLY spelling that
            // turns a base allowlist OFF. takeIf-then-?: collapsed those two, so empty restored the
            // base and there was no operator spelling that cleared it. Never materialize an empty
            // set: that would drop every content block of every message, silently.
            blockAllowlist = when (val list = providerCfg.quirks.blockAllowlist) {
                null -> base.request.blockAllowlist
                else -> list.takeIf { it.isNotEmpty() }?.toSet()
            },
            stripCacheControl = providerCfg.quirks.stripCacheControl ?: base.request.stripCacheControl,
            toolNameCap = toolNameCap(providerCfg, base),
        )

    /** V4-110: the tool-name cap is an overlay — an operator's TOML value wins over the head's base
     *  (muse's 64), and absent TOML keeps the base, so an un-edited config is unchanged. Its own
     *  function so [passthroughQuirks] stays under the complexity ceiling. */
    private fun toolNameCap(providerCfg: ProviderConfig, base: PassthroughQuirks): Int =
        providerCfg.quirks.toolNameCap ?: base.request.toolNameCap

    /** TOML table -> dialect policy. Muse inherits its hosted default when the table is absent;
     *  an explicit disabled table or the daemon-wide kill switch turns it off.
     *
     *  Clamped (review 2026-07-24): ToolSurfaceConfig does no validation of its own, so an operator
     *  TOML typo (e.g. `search_limit = 0`) reached `coerceIn(1, policy.searchLimit)` in
     *  ResponsesToolSearchPolicy unclamped and THREW — a client-visible failed turn on every
     *  round that searched, the one place this feature's own NEVER-BELOW-STATUS-QUO law broke.
     *  Clamping here (like every other numeric knob — ConfigService.normalize) makes a bad value
     *  un-armable instead of a live crash. */
    internal fun toolDeferralPolicy(
        t: ToolSurfaceConfig?,
        globalOff: Boolean,
        base: ToolDeferralPolicy? = null,
    ): ToolDeferralPolicy? = when {
        globalOff -> null
        t == null -> base
        !t.enabled -> null
        else -> ToolDeferralPolicy(
            mode = base?.mode ?: ToolSearchMode.CLIENT,
            deferPrefixes = t.deferPrefixes,
            defer = t.defer.toSet(),
            eager = t.eager.toSet(),
            minDeferred = t.minDeferred.coerceAtLeast(MIN_TOOL_SURFACE_FLOOR),
            searchLimit = t.searchLimit.coerceIn(MIN_TOOL_SURFACE_FLOOR, MAX_TOOL_SEARCH_LIMIT),
            searchRounds = t.searchRounds.coerceIn(MIN_TOOL_SURFACE_FLOOR, MAX_TOOL_SEARCH_ROUNDS),
        )
    }
}
