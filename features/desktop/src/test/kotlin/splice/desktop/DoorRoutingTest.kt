// Unit tests for DoorRouting auto-mode security review routing:
// - Non-Anthropic-only lineup still refuses normal bare Claude models (Nov 17 contract) while routing auto-mode
//   reviews to the session's provider (or default).
// - Mixed Anthropic + non-Anthropic lineup never lets an auto-mode review overwrite sessions[sessionId].
// - Explicit CLAUDE_CODE_AUTO_MODE_MODEL routes the review to that model without overwriting sessions[sessionId].
package splice.desktop

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.SwitchedOff
import splice.core.usage.QuotaFull
import splice.core.usage.QuotaFullWindow
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorModel
import splice.desktop.catalog.SelectorAliases
import splice.head.GatewayTurn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

internal class DoorRoutingTest {
    @Test
    fun `a default on an off provider never sends that session to the first other provider`() {
        val codex = fakeProvider("codex", "gpt", listOf(ModelEntry("gpt", "GPT", contextWindow = 272_000)))
        val off = mapOf("work" to SwitchedOff("providers.work", "certificate missing"))
        val aliases = SelectorAliases(listOf("codex"), off = off)
        val lineup = lineupOf(codex to listOf(doorModel("codex", "gpt"))).copy(aliases = aliases)
        val review = ask("claude-sonnet-5", session = "cold", autoModeReview = true)
        assertNull(DoorRouting().of(lineup, review, default = "claude-work--private", named = true))
        val healthy = DoorRouting().of(lineup, review, default = "codex--gpt", named = true)
        assertEquals("codex", healthy?.provider?.key)
    }

    @Test
    fun `non-Anthropic lineup still refuses normal bare Claude model while routing auto-mode review to Codex`() {
        val codex = fakeProvider(
            key = "codex",
            pinned = "gpt-6.2-sol",
            models = listOf(ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)),
        )
        val lineup = lineupOf(codex to listOf(doorModel("codex", "gpt-6.2-sol")))
        val routing = DoorRouting()

        // Establish session on Codex.
        val first = routing.of(lineup, ask("codex--gpt-6.2-sol", session = "s1"), default = null, named = true)
        assertEquals("codex" to "gpt-6.2-sol", first?.let { it.provider.key to it.upstream })

        // Normal user request for bare claude-sonnet-5 is STILL refused (Nov 17 contract).
        assertNull(routing.of(lineup, ask("claude-sonnet-5", session = "s1"), default = null, named = true))

        // Auto-mode review for claude-sonnet-5 routes to the session's Codex provider.
        val review = routing.of(
            lineup,
            ask("claude-sonnet-5", session = "s1", autoModeReview = true),
            default = null,
            named = true,
        )
        assertEquals("codex" to "gpt-6.2-sol", review?.let { it.provider.key to it.upstream })

        // Even with no prior session turn, auto-mode review falls back to caller's default provider.
        val cold = DoorRouting().of(
            lineup,
            ask("claude-sonnet-5", session = "cold", autoModeReview = true),
            default = "codex--gpt-6.2-sol",
            named = true,
        )
        assertEquals("codex" to "gpt-6.2-sol", cold?.let { it.provider.key to it.upstream })
    }

    @Test
    fun `non-Anthropic provider with sonnet model_slot uses it for auto-mode review`() {
        val codex = fakeProvider(
            key = "codex",
            pinned = "gpt-6.2-sol",
            models = listOf(
                ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000),
                ModelEntry("gpt-6-luna", "GPT-6 Luna", contextWindow = 272_000),
            ),
            tiers = mapOf("sonnet" to "gpt-6-luna"),
        )
        val lineup = lineupOf(
            codex to listOf(doorModel("codex", "gpt-6.2-sol"), doorModel("codex", "gpt-6-luna")),
        )
        val routing = DoorRouting()
        routing.of(lineup, ask("codex--gpt-6.2-sol", session = "s-slot"), default = null, named = true)

        val review = routing.of(
            lineup,
            ask("claude-sonnet-5", session = "s-slot", autoModeReview = true),
            default = null,
            named = true,
        )
        assertEquals("codex" to "gpt-6-luna", review?.let { it.provider.key to it.upstream })
    }

    @Test
    fun `mixed lineup routes auto-mode review to Anthropic without overwriting Codex session provider`() {
        val codex = fakeProvider(
            key = "codex",
            pinned = "gpt-6.2-sol",
            models = listOf(ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)),
            tiers = mapOf("haiku" to "gpt-6-mini"),
        )
        val claude = fakeProvider(
            key = "claude",
            pinned = "claude-sonnet-5",
            models = listOf(
                ModelEntry("claude-sonnet-5", "Sonnet 5", contextWindow = 200_000),
                ModelEntry("claude-haiku-4-5", "Haiku 4.5", contextWindow = 200_000),
            ),
        )
        val lineup = lineupOf(
            codex to listOf(doorModel("codex", "gpt-6.2-sol")),
            claude to listOf(doorModel("claude", "claude-sonnet-5"), doorModel("claude", "claude-haiku-4-5")),
        )
        val routing = DoorRouting()

        // Session starts on Codex.
        val main = routing.of(lineup, ask("codex--gpt-6.2-sol", session = "mix-1"), default = null, named = true)
        assertEquals("codex", main?.provider?.key)

        // Auto-mode review asks for claude-sonnet-5 -> served by Anthropic, does NOT mutate sessions["mix-1"].
        val review = routing.of(
            lineup,
            ask("claude-sonnet-5", session = "mix-1", autoModeReview = true),
            default = null,
            named = true,
        )
        assertEquals("claude" to "claude-sonnet-5", review?.let { it.provider.key to it.upstream })

        // Subsequent haiku tier call in the same session still routes to Codex!
        val sideCall = routing.of(lineup, ask("haiku", session = "mix-1"), default = null, named = true)
        assertEquals("codex" to "gpt-6-mini", sideCall?.let { it.provider.key to it.upstream })
    }

    @Test
    fun `auto-mode review falls back to session provider when Anthropic account is at quota limit`() {
        val codex = fakeProvider(
            key = "codex",
            pinned = "gpt-6.2-sol",
            models = listOf(ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)),
        )
        val full = QuotaFull(QuotaFullWindow.FIVE_HOUR, resetsAtEpochSeconds = 1_800_000_000L)
        val claude = fakeProvider(
            key = "claude",
            pinned = "claude-sonnet-5",
            models = listOf(ModelEntry("claude-sonnet-5", "Sonnet 5", contextWindow = 200_000)),
            quotaFull = full,
        )
        val lineup = lineupOf(
            codex to listOf(doorModel("codex", "gpt-6.2-sol")),
            claude to listOf(doorModel("claude", "claude-sonnet-5", full = full)),
        )
        val routing = DoorRouting()
        routing.of(lineup, ask("codex--gpt-6.2-sol", session = "q-1"), default = null, named = true)

        val review = routing.of(
            lineup,
            ask("claude-sonnet-5", session = "q-1", autoModeReview = true),
            default = null,
            named = true,
        )
        assertEquals("codex" to "gpt-6.2-sol", review?.let { it.provider.key to it.upstream })
    }

    @Test
    fun `explicit CLAUDE_CODE_AUTO_MODE_MODEL routes to Codex without hijacking a Claude session`() {
        val codex = fakeProvider(
            key = "codex",
            pinned = "gpt-6.2-sol",
            models = listOf(ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)),
        )
        val claude = fakeProvider(
            key = "claude",
            pinned = "claude-opus-5-5",
            models = listOf(
                ModelEntry("claude-opus-5-5", "Opus 5.5", contextWindow = 200_000),
                ModelEntry("claude-haiku-4-5", "Haiku 4.5", contextWindow = 200_000),
            ),
            tiers = mapOf("haiku" to "claude-haiku-4-5"),
        )
        val lineup = lineupOf(
            codex to listOf(doorModel("codex", "gpt-6.2-sol")),
            claude to listOf(doorModel("claude", "claude-opus-5-5"), doorModel("claude", "claude-haiku-4-5")),
        )
        val routing = DoorRouting()

        // Session starts on Claude.
        val main = routing.of(lineup, ask("claude-opus-5-5", session = "cl-1"), default = null, named = true)
        assertEquals("claude" to "claude-opus-5-5", main?.let { it.provider.key to it.upstream })

        // Explicit CLAUDE_CODE_AUTO_MODE_MODEL sends claude-codex--gpt-6.2-sol for the auto-mode review.
        val review = routing.of(
            lineup,
            ask("claude-codex--gpt-6.2-sol", session = "cl-1", autoModeReview = true),
            default = null,
            named = true,
        )
        assertEquals("codex" to "gpt-6.2-sol", review?.let { it.provider.key to it.upstream })

        // Subsequent haiku tier call stays on Claude.
        val sideCall = routing.of(lineup, ask("haiku", session = "cl-1"), default = null, named = true)
        assertEquals("claude" to "claude-haiku-4-5", sideCall?.let { it.provider.key to it.upstream })
    }

    @Test
    fun `a model check before a switch to a Claude model is answered by the provider that serves it`() {
        // Codex names a model for the sonnet tier that it no longer serves, as a roster change leaves it.
        val codex = fakeProvider(
            key = "codex",
            pinned = "gpt-6.2-sol",
            models = listOf(ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)),
            tiers = mapOf("sonnet" to "gpt-retired"),
        )
        val claude = fakeProvider(
            key = "claude",
            pinned = "claude-sonnet-5",
            models = listOf(ModelEntry("claude-sonnet-5", "Sonnet 5", contextWindow = 200_000)),
        )
        val lineup = lineupOf(
            codex to listOf(doorModel("codex", "gpt-6.2-sol")),
            claude to listOf(doorModel("claude", "claude-sonnet-5")),
        )
        val routing = DoorRouting()

        // A session on Codex is switched to Claude Sonnet: the check runs where the turn will.
        routing.of(lineup, ask("codex--gpt-6.2-sol", session = "sw-1"), default = null, named = true)
        val held = routing.of(lineup, check("claude-sonnet-5", session = "sw-1"), default = null, named = true)
        assertEquals("claude" to "claude-sonnet-5", held?.let { it.provider.key to it.upstream })

        // So does the check of a session the door has not seen, whose caller's default model is a Codex one.
        val cold = DoorRouting().of(
            lineup,
            check("claude-sonnet-5", session = "sw-2"),
            default = "codex--gpt-6.2-sol",
            named = true,
        )
        assertEquals("claude" to "claude-sonnet-5", cold?.let { it.provider.key to it.upstream })

        // With no provider serving the Claude model, the check still runs the default, as at start-up.
        val alone = lineupOf(codex to listOf(doorModel("codex", "gpt-6.2-sol")))
        val unserved = DoorRouting().of(
            alone,
            check("claude-sonnet-5", session = "sw-3"),
            default = "codex--gpt-6.2-sol",
            named = true,
        )
        assertEquals("codex" to "gpt-retired", unserved?.let { it.provider.key to it.upstream })
    }

    private fun ask(model: String, session: String, autoModeReview: Boolean = false): DoorAsk = DoorAsk(
        request = buildJsonObject { put("model", model) },
        model = model,
        session = session,
        autoModeReview = autoModeReview,
    )

    /** Claude Code's one-token model check, as it sends it before a model switch. */
    private fun check(model: String, session: String): DoorAsk = DoorAsk(
        request = buildJsonObject {
            put("model", model)
            put("max_tokens", 1)
        },
        model = model,
        session = session,
    )

    private fun lineupOf(vararg providers: Pair<DoorProvider, List<DoorModel>>): DesktopLineup =
        DesktopLineup(
            providers.map { it.first },
            providers.flatMap { it.second },
            emptyList(),
            SelectorAliases(providers.map { it.first.key }),
        )

    private fun doorModel(provider: String, id: String, full: QuotaFull? = null): DoorModel =
        DoorModel("$provider--$id", id, provider, id, full = full)

    private fun fakeProvider(
        key: String,
        pinned: String,
        models: List<ModelEntry>,
        tiers: Map<String, String> = emptyMap(),
        quotaFull: QuotaFull? = null,
    ): DoorProvider = object : DoorProvider {
        override val key: String = key
        override val catalog: ModelCatalog = ModelCatalog(
            discoveryPrefix = "$key--",
            pinnedModel = pinned,
            models = models,
            defaultContextWindow = 200_000,
        )
        override val tiers: Map<String, String> = tiers
        override val pinnedModel: String = pinned
        override val dialect: String? = null
        override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
        override val usesLogin: Boolean = true
        override val forwardsClientAuth: Boolean = false
        override val maxRequestBytes: Int = 1_000_000
        override val requestReadTimeoutMs: Long = 10_000L
        override fun quotaFull(): QuotaFull? = quotaFull
        override suspend fun login(): ProviderLogin = ProviderLogin.Ready
        override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("unused in routing test")
        override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("unused in routing test")
    }
}
