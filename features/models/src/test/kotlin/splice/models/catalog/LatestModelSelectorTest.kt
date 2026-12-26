package splice.models.catalog

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class LatestModelSelectorTest {
    private val selector = LatestModelSelector()

    @Test
    fun `selects newest Anthropic models per tier and prefers undated alias at equal version`() {
        val models = listOf(
            "claude-opus-5-5",
            "claude-opus-5",
            "claude-opus-4-8",
            "claude-opus-4-5-20251101",
            "claude-sonnet-5-5",
            "claude-sonnet-5",
            "claude-sonnet-4-6",
            "claude-sonnet-4-5-20250929",
            "claude-haiku-5-5",
            "claude-haiku-4-5",
            "claude-fable-5-2",
            "claude-fable-5-1",
            "claude-fable-5",
        )
        assertEquals(
            setOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5", "claude-fable-5-2"),
            selector.select(models),
        )
    }

    @Test
    fun `selects newest OpenAI and Codex models across distinct variant families`() {
        val models = listOf(
            "gpt-6.2",
            "gpt-6.1",
            "gpt-5.4",
            "gpt-6.2-codex",
            "gpt-6.1-codex",
            "gpt-5.3-codex",
            "gpt-6.2-codex-mini",
            "gpt-5.1-codex-mini",
            "gpt-6-mini",
            "gpt-5.4-mini",
            "o4-mini",
            "o3-mini",
            "o3",
            "o1",
        )
        assertEquals(
            setOf("gpt-6.2", "gpt-6.2-codex", "gpt-6.2-codex-mini", "gpt-6-mini", "o4-mini", "o3"),
            selector.select(models),
        )
    }

    @Test
    fun `selects newest Gemini and Antigravity models and prefers stable over preview at same version`() {
        val models = listOf(
            "gemini-4-pro",
            "gemini-4-pro-preview",
            "gemini-3.5-pro",
            "gemini-2.5-pro",
            "gemini-4-flash",
            "gemini-2.5-flash",
            "gem-4-neon",
            "gem-3-neon",
        )
        assertEquals(
            setOf("gemini-4-pro", "gemini-4-flash", "gem-4-neon"),
            selector.select(models),
        )
    }

    @Test
    fun `selects newest Grok, Kimi, Muse, and DeepSeek models while preserving functional variants`() {
        val grok = listOf(
            "grok-4.7",
            "grok-4.6",
            "grok-4.3",
            "grok-build-latest",
            "grok-4.20-0309-reasoning",
            "grok-4.20-0309-non-reasoning",
        )
        assertEquals(
            setOf("grok-4.7", "grok-build-latest", "grok-4.20-0309-reasoning", "grok-4.20-0309-non-reasoning"),
            selector.select(grok),
        )

        val kimi = listOf("k3.1-pro", "k3-pro", "k3.1-pro-highspeed", "k3", "k2.5", "k3-256k")
        assertEquals(setOf("k3.1-pro", "k3.1-pro-highspeed", "k3", "k3-256k"), selector.select(kimi))

        val muse = listOf(
            "muse-spark-1.3",
            "muse-spark-1.2",
            "muse-spark-1.1",
            "muse-spark-1.3-contributor",
            "muse-spark-1.2-contributor",
            "muse-ember-1.0",
        )
        assertEquals(
            setOf("muse-spark-1.3", "muse-spark-1.3-contributor", "muse-ember-1.0"),
            selector.select(muse),
        )

        val deepseek = listOf("deepseek-v4-pro", "deepseek-v3.2-pro", "deepseek-flash")
        assertEquals(setOf("deepseek-v4-pro", "deepseek-flash"), selector.select(deepseek))
    }

    @Test
    fun `preserves vendor namespace and strips window suffix when selecting latest`() {
        val models = listOf(
            "anthropic/claude-opus-5-5[1m]",
            "anthropic/claude-opus-4-6",
            "openai/gpt-6.2",
            "openai/gpt-6.1",
        )
        assertEquals(setOf("anthropic/claude-opus-5-5", "openai/gpt-6.2"), selector.select(models))
    }

    @Test
    fun `dynamically selects unseen future versions without any hardcoded model allowlist`() {
        val futureModels = listOf(
            "claude-opus-5-5",
            "claude-opus-9-2",
            "5.6-sol",
            "6-sol",
            "6.2-sol",
            "7.4-sol",
            "6-astra",
            "6.2-astra",
            "5.6-luna",
            "6-luna",
            "5.6-terra",
            "6.1-terra",
            "grok-4.7",
            "grok-9.0",
            "grok-4.20-multi-agent-0309",
            "gemini-4-neon",
            "gemini-5-neon",
            "gemini-4-carbon",
            "gemini-4-argon",
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
            "local-custom-coder",
        )
        assertEquals(
            setOf(
                "claude-opus-9-2",
                "7.4-sol",
                "6.2-astra",
                "6-luna",
                "6.1-terra",
                "grok-9.0",
                "grok-4.20-multi-agent-0309",
                "gemini-5-neon",
                "gemini-4-carbon",
                "gemini-4-argon",
                "gemini-4-hydrogen",
                "gemini-3.8-flash",
                "local-custom-coder",
            ),
            selector.select(futureModels),
        )
    }

    // The IDs and `created` dates of OpenRouter's own list, Dec 2026.
    @Test
    fun `a provider's own dates order the versions its numbers cannot`() {
        val grok = mapOf(
            "x-ai/grok-4.3" to 1_777_591_821L,
            "x-ai/grok-4.7" to 1_790_007_541L,
            "x-ai/grok-4.20" to 1_774_979_019L,
            "x-ai/grok-4.6" to 1_786_548_957L,
        )
        assertEquals(setOf("x-ai/grok-4.7"), selector.select(grok.keys.toList(), grok))
        val undatedRow = grok - "x-ai/grok-4.3"
        assertEquals(
            setOf("x-ai/grok-4.20"),
            selector.select(grok.keys.toList(), undatedRow),
            "a version the provider does not date leaves the numbers to decide",
        )
        // A later snapshot of an older version does not make that version the newest, nor outrank its own alias.
        val snapshots = mapOf("gpt-5" to 100L, "gpt-5-2025-08-07" to 300L, "gpt-5.5" to 200L)
        assertEquals(setOf("gpt-5.5"), selector.select(snapshots.keys.toList(), snapshots))
        val oneVersion = snapshots - "gpt-5.5"
        assertEquals(setOf("gpt-5"), selector.select(oneVersion.keys.toList(), oneVersion))
    }

    @Test
    fun `a date in an ID is never read as its version, however it is written`() {
        val newest = mapOf(
            listOf("mistral-large-2512", "mistral-large-4-0", "mistral-large-2411") to "mistral-large-4-0",
            listOf("mistral-medium-2505", "mistral-medium-2508") to "mistral-medium-2508",
            listOf("qwen3.5-plus-02-15", "qwen3.5-plus-20260420") to "qwen3.5-plus-20260420",
            listOf("gpt-4o-2024-05-13", "gpt-4o-2024-11-20", "gpt-4o") to "gpt-4o",
            listOf("gpt-4o-2024-05-13", "gpt-4o-2024-11-20") to "gpt-4o-2024-11-20",
            listOf("gpt-5-2025-08-07", "gpt-5.5") to "gpt-5.5",
            listOf("command-r-08-2024", "command-r-03-2025") to "command-r-03-2025",
            listOf("qwen-max-0923", "qwen-max") to "qwen-max",
        )
        newest.forEach { (listed, expected) -> assertEquals(setOf(expected), selector.select(listed)) }
    }

    @Test
    fun `handles empty input and dated-only snapshots deterministically`() {
        assertEquals(emptySet<String>(), selector.select(emptyList()))
        assertEquals(
            setOf("claude-opus-4-5-20251101"),
            selector.select(listOf("claude-opus-4-5-20250901", "claude-opus-4-5-20251101")),
        )
    }
}
