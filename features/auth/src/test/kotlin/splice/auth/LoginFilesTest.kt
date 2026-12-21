package splice.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.topology.TopologyLoader
import java.nio.file.Paths

class LoginFilesTest {
    @Test
    fun `oauth login writes to the provider configured auth file`() {
        val provider = ProviderConfig(
            dialect = Dialect.OPENAI_RESPONSES,
            baseUrl = "https://example.invalid",
            auth = AuthConfig("chatgpt-oauth", file = "/tmp/splice-custom-auth.json"),
        )
        assertEquals(
            Paths.get("/tmp/splice-custom-auth.json"),
            LoginFiles.oauthAuthPath(provider),
        )
    }

    // 2026-09-05: a head with no auth.file signs in to SPLICE's own file for its kind — never the
    // native app's (~/.grok/auth.json here), whose refresh rotation would invalidate splice's session.
    @Test
    fun `oauth login defaults to the splice-owned file for the kind, never the native app's`() {
        val provider = ProviderConfig(
            dialect = Dialect.OPENAI_RESPONSES,
            baseUrl = "https://example.invalid",
            auth = AuthConfig("grok-oauth"),
        )
        val path = LoginFiles.oauthAuthPath(provider)
        assertEquals(Paths.get(TopologyLoader.expandHome("~/.config/splice/auth/grok.json")), path)
        assertFalse(path.endsWith(Paths.get(".grok", "auth.json")))
    }

    @Test
    fun `muse oauth login defaults to the splice-owned file, never the Muse Code CLI's`() {
        val provider = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://api.meta.ai",
            auth = AuthConfig("muse-oauth"),
        )
        val path = LoginFiles.oauthAuthPath(provider)
        assertEquals(Paths.get(TopologyLoader.expandHome("~/.config/splice/auth/muse.json")), path)
        assertFalse(path.endsWith(Paths.get("muse", "auth.json")))
    }
}
