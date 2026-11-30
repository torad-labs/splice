package splice.app.cli.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class LoginCommandTest {

    @Test
    fun `bare splice login opens Splice Console Accounts and honours no-browser`(@TempDir tmp: Path) {
        val opened = mutableListOf<Boolean>()
        val out = mutableListOf<String>()
        val ok = UserHome.within(tmp) {
            kotlinx.coroutines.runBlocking {
                val cmd = LoginCommand(
                    output = { out += it },
                    openConsole = { openBrowser ->
                        opened += openBrowser
                        true
                    },
                )
                cmd.login(arg = null) && cmd.login(arg = null, openBrowser = false)
            }
        }
        assertTrue(ok)
        assertEquals(
            listOf(true, false),
            opened,
            "bare `splice login` must open Console Accounts and honour --no-browser",
        )
        assertTrue(out.none { "which head" in it }, out.toString())
        val parser = splice.app.cli.CommandParser()
        assertEquals(splice.app.cli.Command.Login(null, noBrowser = false), parser.parse(arrayOf("login")))
        assertEquals(
            splice.app.cli.Command.Login(null, noBrowser = true),
            parser.parse(arrayOf("login", "--no-browser")),
        )
        assertEquals(null, parser.parse(arrayOf("login", "codex", "--no-browser")))
    }

    @Test
    fun `oauth login writes to the provider configured auth file`() {
        val provider = ProviderConfig(
            dialect = Dialect.OPENAI_RESPONSES,
            baseUrl = "https://example.invalid",
            auth = AuthConfig("chatgpt-oauth", file = "/tmp/splice-custom-auth.json"),
        )
        assertEquals(
            Paths.get("/tmp/splice-custom-auth.json"),
            LoginCommand().oauthAuthPath(provider),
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
        val path = LoginCommand().oauthAuthPath(provider)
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
        val path = LoginCommand().oauthAuthPath(provider)
        assertEquals(Paths.get(TopologyLoader.expandHome("~/.config/splice/auth/muse.json")), path)
        assertFalse(path.endsWith(Paths.get("muse", "auth.json")))
    }

    @Test
    fun `OAuth account refusal prints its authored reason`() {
        val topology = TopologyLoader.parse(OAUTH_HEAD_TOML)
        val provider = topology.providers.getValue("codex")
        val out = java.io.ByteArrayOutputStream()
        val saved = System.out
        System.setOut(java.io.PrintStream(out))
        val ok = try {
            kotlinx.coroutines.runBlocking {
                LoginCommand().runLoginFlow("codex", provider, topology, label = "Private Email")
            }
        } finally {
            System.setOut(saved)
        }

        assertFalse(ok)
        assertTrue(out.toString().contains("invalid OAuth account label"), out.toString())
        assertFalse(out.toString().contains("Private Email"), out.toString())
        assertFalse(out.toString().contains("withheld"), out.toString())
    }

    /** Nov 30, 2026: `splice login <provider>` signs that provider in by its own key, as the gateway reads it: the
     *  api-key prompt stores under the var the provider's key names. It answered "unknown head 'openrouter' (heads:
     *  [])" on a splice.toml with no head. This replaced a test that pinned the var to a HEAD's key (DR-97): heads are
     *  gone, and a head's name is now an unknown provider. */
    @Test
    fun `login takes a provider key on an install with no heads and signs it in`(@TempDir tmp: Path) {
        val printed = loginOn(tmp, GATEWAY_ONLY_TOML, "openrouter")
        assertTrue(printed.contains("splice key set OPENROUTER_API_KEY --stdin"), printed)
        assertFalse(printed.contains("unknown head"), printed)
    }

    @Test
    fun `login names the providers when its word is not a provider's key`(@TempDir tmp: Path) {
        val printed = loginOn(tmp, GATEWAY_ONLY_TOML, "nope")
        assertTrue(printed.contains("splice: no provider 'nope' (providers: [anthropic, openrouter])"), printed)
    }

    /** A head's name, or its command, is not a provider: `claude-fast login` and `splice login fast` say so and name
     *  the providers, where they used to sign the head's provider in under the head's key. */
    @Test
    fun `a head's name or command is an unknown provider`(@TempDir tmp: Path) {
        for (word in listOf("fast", "claude-fast")) {
            val printed = loginOn(tmp, FAST_HEAD_TOML, word)
            assertTrue(printed.contains("splice: no provider '$word' (providers: [openrouter])"), printed)
            assertFalse(printed.contains("FAST_API_KEY"), printed)
        }
    }

    @Test
    fun `--discard on a Claude provider says there is no head login to drop and where accounts are removed`(
        @TempDir tmp: Path,
    ) {
        val printed = loginOn(tmp, GATEWAY_ONLY_TOML, "anthropic", discard = true)
        val said = "splice: --discard has nothing to drop on 'anthropic'; " +
            "remove an account on the console's Accounts page"
        assertTrue(printed.contains(said), printed)
    }

    /** What `splice login <word>` prints over the config [toml], with the home redirected to [tmp]. */
    private fun loginOn(
        tmp: Path,
        toml: String,
        word: String,
        discard: Boolean = false,
    ): String {
        val config = tmp.resolve(".config").resolve("splice").resolve("splice.toml")
        Files.createDirectories(config.parent)
        Files.writeString(config, toml)
        val out = java.io.ByteArrayOutputStream()
        val savedOut = System.out
        System.setOut(java.io.PrintStream(out))
        try {
            UserHome.within(tmp) {
                assertEquals(config, TopologyLoader.configPath(), "the redirected config path is login()'s")
                val label = "work".takeIf { discard }
                kotlinx.coroutines.runBlocking { LoginCommand().login(word, label = label, discard = discard) }
            }
        } finally {
            System.setOut(savedOut)
        }
        return out.toString()
    }
}

private const val OAUTH_HEAD_TOML = """
[daemon]
control_port = 3096

[providers.codex]
dialect = "openai-responses"
base_url = "https://example.invalid"
auth = { kind = "chatgpt-oauth" }
[[providers.codex.models]]
id = "gpt-test"
context_window = 200000

[heads.codex]
provider = "codex"
port = 3101
discovery_prefix = "claude-codex--"
pinned_model = "gpt-test"
"""

/** A head whose key and command differ from its provider's key, with no explicit auth.env: neither names the
 *  provider. */
private const val FAST_HEAD_TOML = """
[daemon]
control_port = 3096

[providers.openrouter]
dialect = "openai-chat"
base_url = "https://example.invalid"
auth = { kind = "api-key" }

[[providers.openrouter.models]]
id = "m"
label = "M"
context_window = 200000

[heads.fast]
provider = "openrouter"
port = 3101
discovery_prefix = "claude-fast--"
pinned_model = "m"

[heads.fast.claude]
command = "claude-fast"
"""

/** A splice.toml that declares providers and no head: the gateway serves them alone. */
private const val GATEWAY_ONLY_TOML = """
[daemon]
control_port = 3096

[providers.openrouter]
dialect = "openai-chat"
base_url = "https://example.invalid"
auth = { kind = "api-key" }

[[providers.openrouter.models]]
id = "m"
label = "M"
context_window = 200000

[providers.anthropic]
dialect = "anthropic-passthrough"
base_url = "https://api.anthropic.com"
auth = { kind = "client" }

[[providers.anthropic.models]]
id = "claude-opus-5-5"
label = "Claude Opus 5.5"
context_window = 1000000
"""
