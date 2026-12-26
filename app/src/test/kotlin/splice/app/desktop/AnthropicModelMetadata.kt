package splice.app.desktop

/** Example listing data only. A refreshed roster must not retain a description absent from the new response.
 *  Source: https://platform.claude.com/docs/en/models/overview and the published model catalog */
internal object AnthropicModelMetadata {
    internal const val ANTHROPIC_HOST: String = "api.anthropic.com"
    internal val descriptions: Map<String, String> = mapOf(
        "claude-opus-5-5" to "For long-running agentic coding and knowledge work.",
        "claude-opus-5" to "Claude Opus for deep reasoning and long-running tasks.",
        "claude-sonnet-5-5" to "Balances speed and capability for coding and knowledge work.",
        "claude-sonnet-5" to "Claude Sonnet for coding and agentic tasks.",
        "claude-fable-5" to "Claude Fable for demanding reasoning and agentic work.",
        "claude-fable-5-1" to "Claude Fable for demanding reasoning and agentic work.",
        "claude-haiku-4-5" to "Claude Haiku for fast, efficient tasks.",
        "claude-fable-5-2" to "For demanding reasoning and long-horizon agentic work.",
        "claude-haiku-5-5" to "For fast, high-volume tasks such as classification and routing.",
        "claude-opus-4-8" to "Claude Opus for coding, reasoning and agentic work.",
        "claude-opus-4-7" to "Claude Opus for coding, reasoning and agentic work.",
        "claude-opus-4-6" to "Claude Opus for complex reasoning and coding.",
        "claude-opus-4-5-20251101" to "Claude Opus 4.5 with manual thinking.",
        "claude-sonnet-4-6" to "Claude Sonnet for everyday coding and knowledge work.",
        "claude-sonnet-4-5-20250929" to "Claude Sonnet 4.5 with manual thinking.",
    )
}
