package splice.core.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ProviderFamilyRuleTest {
    private val rule = ProviderFamilyRule()

    private fun provider(kind: String, url: String, dialect: Dialect = Dialect.OPENAI_CHAT) =
        ProviderConfig(dialect = dialect, baseUrl = url, auth = AuthConfig(kind = kind))

    @Test
    fun `the family follows the provider, never the wire it speaks`() {
        // The operator's claude-deepseek: the Anthropic dialect, an api key, DeepSeek's host.
        val deepseek = provider(API_KEY_WIRE, "https://api.deepseek.com/anthropic", Dialect.ANTHROPIC_PASSTHROUGH)
        assertEquals("deepseek", rule.of("deepseek", deepseek))
        assertEquals("anthropic", rule.of("anthropic", provider("client", "https://api.anthropic.com")))
        assertEquals("openai", rule.of("codex", provider("chatgpt-oauth", "https://chatgpt.com/backend-api/codex")))
        assertEquals("moonshot", rule.of("kimi", provider("kimi-oauth", "https://api.kimi.com/coding")))
        assertEquals("xai", rule.of("grok", provider(API_KEY_WIRE, "https://api.x.ai/v1")), "the registry's alias")
    }

    @Test
    fun `a known provider on a proxy on this machine keeps its family, unless the operator marked it local`() {
        val proxied = provider(API_KEY_WIRE, "http://127.0.0.1:31990/api/v1")
        assertEquals("openrouter", rule.of("openrouter", proxied))
        assertEquals("local", rule.of("openrouter", proxied.copy(local = true)))
    }

    @Test
    fun `a provider nothing names has no family, rather than a guessed one`() {
        assertNull(rule.of("my-proxy", provider(API_KEY_WIRE, "https://llm.corp.example/v1")))
        assertNull(rule.of("my-proxy", provider("custom-sso", "https://llm.corp.example/v1")))
    }
}
