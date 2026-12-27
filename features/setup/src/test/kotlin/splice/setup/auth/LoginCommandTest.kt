package splice.setup.auth

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.auth.OAuthLoginChoice
import splice.auth.OAuthLoginSpecs
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.wire.HttpStatus
import splice.oauth.codex.LoginCodex
import splice.setup.TestHost
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

class LoginCommandTest {
    private val env = TestHost.env

    @Test
    fun `bare splice login opens Splice Console Accounts and honours no-browser`(@TempDir tmp: Path) {
        val opened = mutableListOf<Boolean>()
        val out = mutableListOf<String>()
        val ok = UserHome.within(tmp) {
            kotlinx.coroutines.runBlocking {
                val cmd = LoginCommand(
                    TestHost.host,
                    env,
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
    }

    @Test
    fun `OAuth account refusal prints its authored reason`(@TempDir home: Path) {
        val out = mutableListOf<String>()
        val ok = UserHome.within(home) {
            val config = home.resolve(".config/splice/splice.toml")
            Files.createDirectories(config.parent)
            Files.writeString(config, OAUTH_HEAD_TOML)
            assertEquals(config, TopologyLoader.configPath(TestHost.env))
            kotlinx.coroutines.runBlocking {
                val codex = OAuthLoginSpecs { _, head, file, label, _ ->
                    OAuthLoginChoice.Browser(LoginCodex().spec(head, file, label))
                }
                LoginCommand(TestHost.host.copy(signIns = codex), env, output = { out += it })
                    .login("codex", label = "Private Email")
            }
        }

        assertFalse(ok)
        assertTrue(out.any { "invalid OAuth account label" in it }, out.toString())
        assertFalse(out.any { "Private Email" in it || "withheld" in it }, out.toString())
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

    /** A custom head still launches, so its name and command still sign in: `claude-fast login` and `splice login
     *  fast` sign in the provider the head sits on, under the provider's key, and say in the launch's words that
     *  custom heads are deprecated and which word to use. This replaced a test pinning them as unknown providers. */
    @Test
    fun `a head's name or command signs in its provider and says heads are deprecated`(@TempDir tmp: Path) {
        for (word in listOf("fast", "claude-fast")) {
            val printed = loginOn(tmp, FAST_HEAD_TOML, word)
            val said = "splice: `$word` is a custom head, and custom heads are deprecated and will be removed in a " +
                "coming release: sign in with `splice login openrouter`"
            assertTrue(printed.contains(said), printed)
            assertTrue(printed.contains("splice key set OPENROUTER_API_KEY --stdin"), printed)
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

    /** `claude` is what a person types for Claude (the acceptance walk did, and got "unknown head 'claude'"): with no
     *  provider of that key, it names the one Claude provider, and the sign-in asks the daemon to add an account to
     *  that provider by its key. The daemon is stood in for; the word's resolution is the real one. */
    @Test
    fun `splice login claude names the Claude provider of an install with no heads`(@TempDir tmp: Path) {
        val config = tmp.resolve(".config").resolve("splice").resolve("splice.toml")
        Files.createDirectories(config.parent)
        Files.writeString(config, GATEWAY_ONLY_TOML)
        val posted = mutableListOf<String>()
        val signedIn = buildJsonObject {
            put("id", "login-1")
            put("state", "signed_in")
            put("label", "Max")
        }
        val daemon = object : ClaudeCliSignInClient {
            override fun mgmtKey(file: Path): String = "mgmt-key"
            override fun getJson(url: String, key: String): JsonObject = signedIn
            override fun postJson(url: String, key: String, body: String): JsonObject = signedIn.also { posted += url }
            override fun post(url: String, key: String, body: String) = CliHttpResponse(HttpStatus.OK, signedIn)
        }
        val lines = mutableListOf<String>()
        val output = TerminalOutput { lines += it }

        val ok = UserHome.within(tmp) {
            assertEquals(config, TopologyLoader.configPath(TestHost.env), "the redirected config path is login()'s")
            runBlocking {
                val cli = ClaudeCliSignIn(output, client = daemon)
                LoginCommand(TestHost.host, env, output, claudeCli = cli, input = config).login("claude")
            }
        }

        assertTrue(ok, "$lines")
        assertEquals(listOf("/api/auth/anthropic/login"), posted.map { java.net.URI(it).path })
    }

    @Test
    fun `login claude names the choices and keeps explicit owners`(@TempDir tmp: Path) {
        val config = tmp.resolve("splice.toml")
        val state = tmp.resolve("state")
        val key = MgmtKey(StatePaths(baseOverride = state, homeDir = tmp)).get()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/auth/") { request ->
            val route = request.requestURI.path.removePrefix("/api/auth/").removeSuffix("/login")
            val authenticated = request.requestHeaders.getFirst("Authorization") == "Bearer $key"
            val granted = request.requestMethod == "POST" && authenticated
            val status = if (granted) "signed_in" else "failed"
            val reply = """{"id":"login","state":"$status","label":"$route"}""".toByteArray()
            request.sendResponseHeaders(HttpStatus.OK, reply.size.toLong())
            request.responseBody.use { it.write(reply) }
        }
        server.start()
        try {
            val values = mapOf(
                "HOME" to tmp.toString(),
                "SPLICE_CONFIG" to config.toString(),
                "SPLICE_STATE_DIR" to state.toString(),
                "SPLICE_CONTROL_PORT" to server.address.port.toString(),
            )
            val lines = mutableListOf<String>()
            val output = TerminalOutput { lines += it }
            val cmd = LoginCommand(TestHost.host, EnvReader(values::get), output, input = config)

            val other = """
                [providers.second]
                dialect = "anthropic-passthrough"
                base_url = "https://api.anthropic.com"
                auth = { kind = "client" }
            """.trimIndent()
            Files.writeString(config, GATEWAY_ONLY_TOML + other)
            assertFalse(runBlocking { cmd.login("claude") })
            assertTrue("splice login anthropic" in lines.last() && "splice login second" in lines.last(), "$lines")
            assertTrue(runBlocking { cmd.login("anthropic", "work") })
            assertEquals("splice: signed in as anthropic", lines.last())
            Files.writeString(config, GATEWAY_ONLY_TOML + other.replace("providers.second", "providers.claude"))
            assertTrue(runBlocking { cmd.login("claude") })
            assertEquals("splice: signed in as claude", lines.last())

            val head = """
                [heads.claude]
                provider = "anthropic"
                port = 3104
                discovery_prefix = "claude--"
            """.trimIndent()
            Files.writeString(config, GATEWAY_ONLY_TOML + head)
            assertTrue(runBlocking { cmd.login("claude") })
            assertEquals("splice: signed in as claude", lines.last())
        } finally {
            server.stop(0)
        }
    }

    /** What `splice login <word>` prints over the config [toml], with the home redirected to [tmp]. */
    @Test
    fun `with no name, the choice lists the providers of an install with no heads`(@TempDir tmp: Path) {
        val printed = loginOn(tmp, PROVIDERS_ONLY_TOML, null, label = "work")

        assertTrue(printed.contains("splice login openrouter, splice login codex"), printed)
    }

    /** A head and a provider both named alpha: the head is what `alpha login` has always reached, so it wins. */
    @Test
    fun `a head wins over a provider of the same name`(@TempDir tmp: Path) {
        val printed = loginOn(tmp, HEAD_AND_PROVIDER_TOML, "alpha")

        assertTrue(printed.contains("splice key set BETA_KEY"), printed)
        assertFalse(printed.contains("ALPHA_API_KEY"), printed)
    }

    private fun loginOn(
        tmp: Path,
        toml: String,
        word: String?,
        discard: Boolean = false,
        label: String? = "work".takeIf { discard },
    ): String {
        val config = tmp.resolve(".config").resolve("splice").resolve("splice.toml")
        Files.createDirectories(config.parent)
        Files.writeString(config, toml)
        val out = java.io.ByteArrayOutputStream()
        val savedOut = System.out
        System.setOut(java.io.PrintStream(out))
        try {
            UserHome.within(tmp) {
                assertEquals(config, TopologyLoader.configPath(TestHost.env), "the redirected config path is login()'s")
                val signedIn = runBlocking { LoginCommand(TestHost.host, env).login(word, label, discard) }
                assertFalse(signedIn, "a login that signed no one in must say so")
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

private const val PROVIDERS_ONLY_TOML = """
[providers.openrouter]
dialect = "openai-chat"
base_url = "https://example.invalid"
auth = { kind = "api-key" }

[providers.codex]
dialect = "openai-responses"
base_url = "https://example.invalid"
auth = { kind = "chatgpt-oauth" }
"""

/** A provider named alpha, and a head named alpha on another provider, beta, whose key lives in BETA_KEY. */
private const val HEAD_AND_PROVIDER_TOML = """
[providers.alpha]
dialect = "openai-chat"
base_url = "https://example.invalid"
auth = { kind = "api-key" }

[providers.beta]
dialect = "openai-chat"
base_url = "https://example.invalid"
auth = { kind = "api-key", env = "BETA_KEY" }

[[providers.beta.models]]
id = "m"
label = "M"
context_window = 200000

[heads.alpha]
provider = "beta"
port = 3101
discovery_prefix = "claude-alpha--"
pinned_model = "m"
"""
