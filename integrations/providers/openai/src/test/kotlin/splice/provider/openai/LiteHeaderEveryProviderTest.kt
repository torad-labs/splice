// The lite header is a declared pair, not a dialect default.
package splice.provider.openai

import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.credentials.ApiKeyAuthProvider
import kotlin.time.Duration.Companion.seconds

class LiteHeaderEveryProviderTest {
    @Test
    fun `an api-key openai head pinned to openai slash gpt-6 emits nothing`() {
        val built = provider(OpenAiQuirks().defaultQuirks(), model = "openai/gpt-6")
            .buildTurn(body("openai/gpt-6"), compact = false, sessionId = "s")
        assertNull(built.extraHeaders["x-openai-internal-codex-responses-lite"])
    }

    @Test
    fun `a lite regex without a header name emits no lite header`() {
        val built = provider(
            ResponsesQuirks(
                providerTag = "claudex",
                lite = ResponsesLiteQuirks(
                    responsesLiteModelRegex = Regex("gpt-5\\.6|gpt-6", RegexOption.IGNORE_CASE),
                ),
            ),
            model = "gpt-6",
        ).buildTurn(body("gpt-6"), compact = false, sessionId = "s")
        assertNull(built.extraHeaders["x-openai-internal-codex-responses-lite"])
    }

    private fun provider(quirks: ResponsesQuirks, model: String) = OpenAiResponsesProvider(
        tuning = ProviderTuning(
            name = ProviderName(key = "openai", label = "openai"),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-openai--",
                models = listOf(ModelEntry(id = model, contextWindow = 1_000_000)),
                defaultContextWindow = 1_000_000,
            ),
            pinnedModel = model,
            auth = ApiKeyAuthProvider("OPENAI_API_KEY", envReader = { "sk-openai-key-abcdef" }),
            locations = ProviderLocations(baseUrl = "https://example.invalid/v1"),
            watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
        ),
        reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, null, null),
        quirks = quirks,
    )

    private fun body(model: String) = AnthropicParse.parseAnthropicBody(
        """{"model":"$model","stream":true,"max_tokens":16,"messages":[{"role":"user","content":"Hi"}]}""",
    )
}
