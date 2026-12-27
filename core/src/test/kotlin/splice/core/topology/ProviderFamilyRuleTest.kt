package splice.core.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ProviderFamilyRuleTest {
    private val rule = ProviderFamilyRule()

    private fun provider(kind: String, url: String, dialect: Dialect = Dialect.OPENAI_CHAT) =
        ProviderConfig(dialect = dialect, baseUrl = url, auth = AuthConfig(kind = kind))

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
