// NEW: Oct 13, 2026 (gaps 461/462) — which dialect reads each [providers.X.quirks] key, so Models offers a command only
// the quirks its dialect reads. QuirksConfig declares the keys for every dialect at once (its header says why it lives in
// :core); the reading is split by QuirksOverlay into each dialect's profile and by the provider arms behind the dialect
// switch. A key no live code reads (the ignored effort_ceiling, the refused compact_effort and code_mode_timeout_ms)
// is in no list, so no page offers it.
package splice.core.topology

/** The dialect and credential restrictions on each quirk, by its splice.toml name. */
public object QuirkReaders {
    private const val RESPONSES_PROFILE = "responses_profile"
    private val managedAuth = AuthKindRegistry.knownKinds().mapTo(linkedSetOf()) { it.wire }
    private val responses = setOf(Dialect.OPENAI_RESPONSES)
    private val chat = setOf(Dialect.OPENAI_CHAT)
    private val passthrough = setOf(Dialect.ANTHROPIC_PASSTHROUGH)

    private val byQuirk: Map<String, Set<Dialect>> = buildMap {
        put(RESPONSES_PROFILE, responses)
        words(
            "store account_id_header cache_key summary_field tool_choice reasoning_cache",
            "parallel_tool_calls websocket websocket_prefill summary_delivery code_mode code_mode_workers",
            "code_mode_heap code_mode_memory_mb code_mode_models tool_surface",
        ).forEach { put(it, responses) }
        words("reasoning_effort chat_effort_vocabulary stream_usage slot_affinity replay_reasoning")
            .forEach { put(it, chat) }
        words(
            "mfjs block_allowlist strip_cache_control synthesize_signatures map_thinking_adaptive",
            "reanchor_prefill",
        ).forEach { put(it, passthrough) }
        // Muse's responses arm caps tool names as the passthrough does; the upstream client compresses for all
        put("tool_name_cap", responses + passthrough)
        put("strip_sampling_params", chat + passthrough)
        put("zstd_request_body", Dialect.entries.toSet())
    }

    private fun words(vararg lines: String): List<String> = lines.flatMap { it.split(' ') }

    /** Registered kinds have dedicated arms. Unregistered kinds, including command credentials, use the key arm. */
    public fun excludedAuthKinds(quirk: String): Set<String> =
        if (quirk == RESPONSES_PROFILE) managedAuth else emptySet()

    private fun supports(quirk: String, provider: ProviderConfig): Boolean =
        provider.dialect in of(quirk) && provider.auth.kind !in excludedAuthKinds(quirk)

    public fun profileFinding(key: String, provider: ProviderConfig): TopologyFinding? {
        if (provider.quirks.responsesProfile == null) return null
        if (supports(RESPONSES_PROFILE, provider)) return null
        return TopologyFinding(
            "providers.$key.quirks.$RESPONSES_PROFILE",
            "Only openai-responses providers using an API key read this profile; remove it from this provider.",
        )
    }

    /** The dialects that read [quirk]; none for a key no live code reads. */
    public fun of(quirk: String): Set<Dialect> = byQuirk[quirk].orEmpty()
}
