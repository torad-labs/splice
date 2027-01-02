package splice.setup.status

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.status.CredentialPresence
import splice.core.GATEWAY_VERSION
import splice.core.config.UserHome
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.daemonclient.DaemonProbe
import splice.daemonclient.HealthHeads
import splice.daemonclient.HealthProbe
import splice.daemonclient.HealthView
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.daemonclient.gateway.GatewayRead
import splice.daemonclient.gateway.GatewaySource
import splice.diagnostics.doctor.AccountPoolsRead
import splice.diagnostics.doctor.accounts.AccountPoolRead
import splice.diagnostics.doctor.accounts.JdkAccountPoolRead
import splice.diagnostics.probe.LocalRuntimeReach
import splice.lifecycle.CapturedStdout
import splice.setup.TestHost
import splice.setup.auth.CliSignIn
import splice.upstream.transport.LocalHttp
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class StatusCommandTest {

    @Test
    fun `status reports switched off settings even when health arrives after the liveness window`(@TempDir home: Path) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = CompletableFuture.delayedExecutor(750, TimeUnit.MILLISECONDS)
        server.createContext("/health") { exchange ->
            val finding = """{"part":"provider studio","reason":"invalid context_window"}"""
            val bytes = """{"ok":true,"version":"$GATEWAY_VERSION","switchedOff":[$finding]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val config = home.resolve("splice.toml")
        Files.writeString(config, "[daemon]\ncontrol_port = ${server.address.port}\n")
        val env = EnvReader { if (it == "SPLICE_CONFIG") config.toString() else null }
        server.start()
        try {
            val out = UserHome.within(home) {
                CapturedStdout.of { StatusCommand(TestHost.out, TestHost.err, TestHost.jar).status(env) }
            }
            assertTrue(out.contains("invalid context_window"), out)
            assertTrue(out.contains("daemon running on ${server.address.port}"), out)
        } finally {
            server.stop(0)
        }
    }

    // Nov 30, 2026: these three read credential and link presence through CliSignIn, which setup and add use; status
    // no longer judges what is served from them (the gateway says), so they moved off StatusCommand with its
    // authPresent and wrapperInstalled.
    @Test
    fun `api-key auth requires a nonblank environment value`() {
        val provider = ProviderConfig(
            dialect = Dialect.OPENAI_CHAT,
            baseUrl = "https://example.invalid",
            auth = AuthConfig("api-key", env = "VENDOR_KEY"),
        )
        val presence = CredentialPresence(TestHost.out)
        assertFalse(presence.configured("vendor", provider) { "" })
        assertFalse(presence.configured("vendor", provider) { null })
        assertTrue(presence.configured("vendor", provider) { "secret" })
    }

    // A kimi-oauth login with default config read permanently not-signed-in until 2026-09-05, when the default became
    // splice's own ~/.config/splice/auth/kimi.json (AuthKind header), never the app's.
    @Test
    fun `kimi-oauth default credential file counts as configured`(@TempDir tmp: Path) {
        val provider = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://example.invalid",
            auth = AuthConfig("kimi-oauth"),
        )
        val creds = Files.createDirectories(tmp.resolve(".config").resolve("splice").resolve("auth"))
        Files.writeString(creds.resolve("kimi.json"), """{"access_token":"k"}""")
        UserHome.within(tmp) {
            assertTrue(CredentialPresence(TestHost.out).configured("kimi", provider) { null })
        }
    }

    // The warning crosses the wire as the daemon's /health body says it: parsed the way the CLI parses it, then drawn
    // by the real status verb under the wordmark.
    @Test
    fun `status prints the newer-client warning a health body carries, and none when it carries none`(
        @TempDir home: Path,
    ) {
        val warning = "Claude Code 9.9.9 is newer than the version splice 0.4.0 was tested with (2.1.289)"
        val warned = """{"version":"0.0.1","ok":true,"clientVersionWarning":"$warning"}"""
        val quiet = """{"version":"0.0.1","ok":true}"""

        UserHome.within(home) {
            val withWarning =
                CapturedStdout.of {
                    StatusCommand(
                        TestHost.out,
                        TestHost.err,
                        TestHost.jar,
                        healthProbe = { HealthProbe.Up(DaemonProbe.parseHealth(warned)) },
                    ).status(TestHost.env)
                }
            val without =
                CapturedStdout.of {
                    StatusCommand(
                        TestHost.out,
                        TestHost.err,
                        TestHost.jar,
                        healthProbe = { HealthProbe.Up(DaemonProbe.parseHealth(quiet)) },
                    ).status(TestHost.env)
                }

            assertTrue(withWarning.lines().any { it.contains("! $warning") }, withWarning)
            assertFalse(without.contains("newer than"), without)
        }
    }

    /** Nov 30, 2026: with the daemon stopped, status says what the gateway serves is unknown. It used to draw a row per
     *  head of splice.toml and judge each from files on disk; it asks the gateway nothing and guesses nothing now. */
    @Test
    fun `with the daemon stopped what the gateway serves is unknown and no provider row is guessed`(
        @TempDir home: Path,
    ) {
        val out = probed(home, HealthProbe.Down)

        val unknown = "what the gateway serves is unknown: the daemon is not running; `splice launch claude` starts it"
        assertTrue(out.contains(unknown), out)
        assertFalse(out.lines().any { it.trimStart().startsWith("provider") }, "no table is drawn:\n$out")
        assertFalse(out.contains("ready"), out)
        assertFalse(out.contains("then /model to pick a model"), out)
    }

    /** A release installed over a running daemon leaves the old one serving sessions: it is running, and a restart is
     *  what it needs, never a launch. */
    @Test
    fun `a daemon of another version reads as running, and a restart is named`(@TempDir home: Path) {
        val heads = HealthHeads(total = 0, ready = 0, failed = 0)
        val out = probed(home, HealthProbe.Up(HealthView("0.0.1", heads = heads)))

        assertTrue(out.contains("daemon running 0.0.1 on "), out)
        assertTrue(out.contains("still runs splice 0.0.1; `splice restart` moves it to $GATEWAY_VERSION"), out)
        assertNotStopped(out)
    }

    @Test
    fun `a daemon slow to answer and a foreign listener are not a stopped daemon`(@TempDir home: Path) {
        val slow = probed(home, HealthProbe.Slow(400))
        assertTrue(slow.contains("is slow to answer"), slow)
        assertTrue(slow.contains("the daemon gave no answer within 400ms"), slow)
        assertNotStopped(slow)

        val foreign = probed(home, HealthProbe.Odd("it answered HTTP 503"))
        assertTrue(foreign.contains("is not splice's daemon (it answered HTTP 503)"), foreign)
        assertNotStopped(foreign)
    }

    /** What status prints when the probe finds [probe]; the gateway is not asked. */
    private fun probed(home: Path, probe: HealthProbe): String {
        writeConfig(home)
        val status = StatusCommand(
            TestHost.out,
            TestHost.err,
            TestHost.jar,
            healthProbe = { probe },
            gateway = GatewaySource { _, _ -> error("only this version's daemon is asked for its gateway") },
        )
        return UserHome.within(home) { CapturedStdout.of { status.status(EnvReader { null }) } }
    }

    private fun assertNotStopped(out: String) {
        assertFalse(out.contains("daemon stopped"), out)
        assertFalse(out.contains("is not running"), out)
    }

    @Test
    fun `status points to claude-splice when installed side-by-side without wrapping default claude`(
        @TempDir home: Path,
    ) {
        val share = Files.createDirectories(home.resolve(".local/share/splice"))
        val shim = Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
        val bin = Files.createDirectories(home.resolve(".local/bin"))
        Files.createSymbolicLink(bin.resolve("claude-splice"), shim)

        val out = probed(home, HealthProbe.Down)

        assertTrue(out.contains("the daemon is not running; `claude-splice` starts it"), out)
        assertFalse(out.contains("then /model to pick a model"), out)
    }

    @Test
    fun `a running daemon whose gateway cannot be read says why rather than drawing rows`(@TempDir home: Path) {
        writeConfig(home)
        val heads = HealthHeads(total = 0, ready = 0, failed = 0)
        val status = StatusCommand(
            TestHost.out,
            TestHost.err,
            TestHost.jar,
            healthProbe = { HealthProbe.Up(HealthView(GATEWAY_VERSION, heads = heads)) },
            localRuntimes = LocalRuntimeReach(LocalHttp { _, _, _ -> null }),
            gateway = GatewaySource { _, _ -> GatewayRead.Unknown("the daemon did not answer /api/gateway") },
        )

        val out = UserHome.within(home) { CapturedStdout.of { status.status(EnvReader { null }) } }

        assertTrue(out.contains("what the gateway serves is unknown: the daemon did not answer /api/gateway"), out)
        assertFalse(out.lines().any { it.trimStart().startsWith("provider") }, out)
    }

    @Test
    fun `status shows a disabled runtime without contacting its endpoint`(@TempDir home: Path) {
        writeConfig(
            home,
            """
            [providers.work]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:8999/work"
            auth = { kind = "api-key", env = "WORK_KEY" }
            ca_file = "missing.pem"

            [capabilities.ledger]
            worker = { kind = "http", url = "http://127.0.0.1:8998/apply" }
            """.trimIndent(),
        )
        val heads = HealthHeads(total = 0, ready = 0, failed = 0)
        val lineup = GatewayLineup(emptyList(), unbuilt = mapOf("work" to "missing.pem"))
        val status = StatusCommand(
            TestHost.out,
            TestHost.err,
            TestHost.jar,
            healthProbe = { HealthProbe.Up(HealthView(GATEWAY_VERSION, heads = heads)) },
            accountPools = AccountPoolRead { _, _ -> AccountPoolsRead.Unread("the daemon did not answer", null) },
            localRuntimes = LocalRuntimeReach(LocalHttp { _, url, _ -> error("disabled endpoint: $url") }),
            gateway = GatewaySource { _, _ -> GatewayRead.Read(lineup) },
        )

        val out = UserHome.within(home) { CapturedStdout.of { status.status(EnvReader { null }) } }

        assertTrue(out.contains("missing.pem"), out)
        assertTrue(out.contains("accounts  not readable: the daemon did not answer"), out)
        assertTrue(out.contains("capability  ledger  off"), out)
        assertFalse(out.contains("\u001B"), "no colour was asked for: $out")
    }

    /** Nov 30, 2026: heads are not something a person sees. A splice.toml that still declares one prints its
     *  provider's row and nothing of the head: no row, port, launcher command, retire line or head login. */
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a head splice toml still declares is not shown`(@TempDir home: Path) {
        writeConfig(home, HEAD)
        val noHeads = HealthHeads(total = 1, ready = 1, failed = 0)
        val lineup = GatewayLineup(listOf(GatewayProvider("deepseek", "DeepSeek", servedModels = 1)))
        val status = StatusCommand(
            TestHost.out,
            TestHost.err,
            TestHost.jar,
            healthProbe = { HealthProbe.Up(HealthView(GATEWAY_VERSION, heads = noHeads)) },
            accountPools = AccountPoolRead { _, _ -> JdkAccountPoolRead().parsed("""{"accounts":[]}""") },
            localRuntimes = LocalRuntimeReach(LocalHttp { _, _, _ -> null }),
            gateway = GatewaySource { _, _ -> GatewayRead.Read(lineup) },
        )

        val out = UserHome.within(home) { CapturedStdout.of { status.status(EnvReader { null }) } }

        val row = out.lines().single { it.contains("deepseek") }
        assertTrue(row.contains("DeepSeek") && row.trimEnd().endsWith("ready"), row)
        // The config line prints this test's random temp folder, whose digits can hold "3199" (Dec 17, 2026, CI).
        val shown = out.lines().filterNot { home.toString() in it }.joinToString("\n")
        for (head in listOf("claude-deep", "3199", "legacy", "retire", "custom head")) {
            assertFalse(shown.contains(head), "'$head' is a head's, not shown:\n$out")
        }
    }

    /** A gateway-only splice.toml: one provider, no head; [extra] is appended to it. */
    private fun writeConfig(home: Path, extra: String = "") {
        val config = Files.createDirectories(home.resolve(".config").resolve("splice")).resolve("splice.toml")
        Files.writeString(
            config,
            "[daemon]\ncontrol_port = 3096\n\n[providers.deepseek]\ndialect = \"openai-chat\"\n" +
                "base_url = \"https://example.invalid\"\nauth = { kind = \"api-key\" }\n" +
                "[[providers.deepseek.models]]\nid = \"m\"\ncontext_window = 8192\n" + extra,
        )
    }

    @Test
    fun `wrapper status honors the configured bin directory`(@TempDir root: Path) {
        val bin = root.resolve("custom-bin")
        Files.createDirectories(bin)
        Files.createSymbolicLink(bin.resolve("claudex"), root.resolve("splice-launch"))
        val env = EnvReader { name -> if (name == "SPLICE_BIN_DIR") bin.toString() else null }
        assertTrue(CliSignIn(TestHost.out, TestHost.err, TestHost.env).wrapperInstalled("claudex", env))
    }
}

/** A head on the deepseek provider, with its own port and launcher command. */
private const val HEAD = """
[heads.deep]
provider = "deepseek"
port = 3199
discovery_prefix = "claude-deep--"
pinned_model = "m"

[heads.deep.claude]
command = "claude-deep"
"""
