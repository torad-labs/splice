// `splice setup` on a machine with Claude Code already signed in: it detects the native login, offers and adds the
// Claude provider without a second sign-in, and turns on Desktop gateway mode with its model.
package splice.setup.wizard

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.desktop.seatd.SeatdAdvice
import splice.desktop.setup.DesktopMode
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.onboarding.DaemonUpProbe
import splice.setup.TestHost
import splice.setup.capability.Capabilities
import splice.setup.capability.DesktopFacts
import splice.setup.capability.HarnessFacts
import splice.setup.capability.HubFacts
import splice.terminal.ConfirmPrompt
import splice.terminal.MultiSelectOutcome
import splice.terminal.Spinner
import splice.terminal.WizardFrame
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

private const val NATIVE_TOKEN = "synthetic-claude-code-token"

private class SetupRun {
    val chrome = StringBuilder()
    val hints = mutableListOf<String>()
    val initial = mutableSetOf<String>()
    val added = mutableListOf<String>()
    val logins = mutableListOf<String>()
    var desktopEnabled = false
    var installed = false
    var log = ""
}

class SetupClaudeLoginTest {
    @Test
    fun `setup detects a signed-in Claude Code login, connects claude, and turns on Desktop gateway`(
        @TempDir home: Path,
    ) {
        val run = interactiveSetup(home)
        assertTrue(run.installed, run.chrome.toString())
        assertEquals(setOf("claude"), run.initial, "the Claude Code login is pre-ticked: ${run.chrome}")
        assertEquals(listOf("claude"), run.added, "setup adds the Claude provider: ${run.chrome}")
        assertTrue(run.logins.isEmpty(), "the existing Claude Code login needs no second sign-in: ${run.logins}")
        assertTrue(run.desktopEnabled, "Desktop gateway mode is offered and turned on: ${run.chrome}")
        assertTrue("Claude Code signed in" in run.chrome, run.chrome.toString())
        assertTrue(run.hints.any { "uses your Claude Code sign-in" in it }, run.hints.toString())
        assertFalse(NATIVE_TOKEN in run.chrome.toString(), "the token must never be printed: ${run.chrome}")
        assertFalse(run.hints.any { NATIVE_TOKEN in it }, "the token must never reach a picker hint: ${run.hints}")
    }

    @Test
    fun `headless setup connects a signed-in Claude Code login without asking for another sign-in`(
        @TempDir home: Path,
    ) {
        val run = headlessSetup(home)
        assertTrue(run.installed, run.log)
        assertEquals(setOf("claude"), run.initial, "headless setup takes the detected Claude Code login by default")
        assertEquals(listOf("claude"), run.added)
        assertTrue(run.logins.isEmpty(), "no duplicate sign-in: ${run.logins}")
        assertFalse("splice login claude" in run.log, "headless setup asks for no Claude sign-in: ${run.log}")
    }

    private fun interactiveSetup(home: Path): SetupRun {
        writeNativeLogin(home)
        val deadPort = TestPorts.reserve()
        val caps = setupCapabilities(
            DesktopFacts(
                Path.of("/usr/bin/claude-desktop"),
                DesktopMode.OFF,
                sideBySideCli = false,
                sideBySideApp = false,
            ),
        )
        val env = setupEnv(home, deadPort)
        val run = SetupRun()
        withHome(home) {
            seedShim(home)
            runBlocking {
                val facts = setupFacts(env, deadPort, caps)
                run.installed = SetupCommand(
                    TestHost.host,
                    prompts = interactivePrompts(run),
                    loginHead = { key ->
                        run.logins += key
                        true
                    },
                    detect = { facts },
                    env = env,
                    effects = interactiveEffects(env, home, run),
                ).setup()
            }
        }
        return run
    }

    private fun interactivePrompts(run: SetupRun) = SetupPrompts(
        TestHost.err,
        frame = WizardFrame(
            out = run.chrome,
            ask = ConfirmPrompt { question, default ->
                when {
                    question == SeatdAdvice.SEATD_INSTALL_QUESTION -> false
                    question == "Continue without connecting a local provider?" -> true
                    question.startsWith("Run one short live turn") -> false
                    else -> default
                }
            },
        ),
        hasConsole = { true },
        pickHeads = HeadPicker { options, selected ->
            run.hints += options.mapNotNull { it.hint }
            run.initial += selected
            MultiSelectOutcome.Chosen(selected.toList())
        },
        pickLaunchers = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
        pickMcpHarnesses = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
        spinner = Spinner(tty = false),
    )

    private fun interactiveEffects(env: EnvReader, home: Path, run: SetupRun) = SetupEffects(
        TestHost.host,
        env,
        add = ProfileAdd { name ->
            run.added += name
            seedClaudeProvider(home)
            true
        },
        restart = DaemonRestart { true },
        launchers = SetupLaunchers(env, osName = "Linux"),
        seatd = existingSeatd(home),
        desktop = DesktopEffects(
            on = DesktopOn {
                run.desktopEnabled = true
                true
            },
            managed = desktopManagedSettings(home),
        ),
    )

    private fun headlessSetup(home: Path): SetupRun {
        writeNativeLogin(home)
        val deadPort = TestPorts.reserve()
        val env = setupEnv(home, deadPort)
        val run = SetupRun()
        run.log = captureStdout {
            withHome(home) {
                seedShim(home)
                runBlocking {
                    val facts = setupFacts(env, deadPort, capabilities = null)
                    run.installed = SetupCommand(
                        TestHost.host,
                        prompts = headlessPrompts(run),
                        loginHead = { key ->
                            run.logins += key
                            true
                        },
                        detect = { facts },
                        env = env,
                        effects = headlessEffects(env, home, run),
                    ).setup()
                }
            }
        }
        return run
    }

    private fun headlessPrompts(run: SetupRun) = SetupPrompts(
        TestHost.err,
        hasConsole = { false },
        pickHeads = HeadPicker { _, selected ->
            run.initial += selected
            MultiSelectOutcome.Chosen(selected.toList())
        },
        pickLaunchers = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
        pickMcpHarnesses = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
        spinner = Spinner(tty = false),
    )

    private fun headlessEffects(env: EnvReader, home: Path, run: SetupRun) = SetupEffects(
        TestHost.host,
        env,
        add = ProfileAdd { name ->
            run.added += name
            seedClaudeProvider(home)
            true
        },
        restart = DaemonRestart { true },
        seatd = existingSeatd(home),
    )

    private fun writeNativeLogin(home: Path) {
        val future = System.currentTimeMillis() + 3_600_000
        Files.createDirectories(home.resolve(".claude"))
        Files.writeString(
            home.resolve(".claude/.credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$NATIVE_TOKEN","refreshToken":"synthetic-refresh",""" +
                """"expiresAt":$future}}""",
        )
    }

    private fun setupCapabilities(desktop: DesktopFacts?) = Capabilities(
        desktop ?: DesktopFacts(null, DesktopMode.OFF, false, false),
        HarnessFacts(null, null, geminiShim = false, synced = emptySet()),
        HubFacts(linux = true, on = false, systemd = false),
        autoUpdate = false,
    )

    private fun setupEnv(home: Path, port: Int) = EnvReader { name ->
        when (name) {
            "HOME" -> home.toString()
            "XDG_CONFIG_HOME" -> home.resolve(".config").toString()
            "SPLICE_CONTROL_PORT" -> port.toString()
            else -> null
        }
    }

    private fun setupFacts(env: EnvReader, port: Int, capabilities: Capabilities?): SetupFacts = SetupDetection(
        env = env,
        credentials = CredentialPresenceProbe { false },
        daemon = DaemonUpProbe { false },
        controlPort = ControlPortResolver { port },
        look = CapabilityProbe { capabilities },
    ).detect()

    private fun seedClaudeProvider(home: Path) {
        val path = home.resolve(".config").resolve("splice").resolve("splice.toml")
        Files.createDirectories(path.parent)
        Files.writeString(
            path,
            """
            [providers.claude]
            dialect = "anthropic-passthrough"
            base_url = "https://api.anthropic.com"
            auth = { kind = "client" }
            """.trimIndent() + "\n",
        )
    }

    private fun existingSeatd(home: Path): SeatdCompanion = object : SeatdCompanion {
        override fun installed() = SeatdInstaller.Location(home.resolve("seatd"), "0.2.0")

        override fun current(): Boolean = false

        override fun hasInstallation(): Boolean = false

        override fun install(retryCommand: String): SeatdInstaller.Result =
            error("seatd must not be installed in this test")
    }

    private fun desktopManagedSettings(home: Path) = ManagedSettings(
        "Linux",
        platformDir = home.resolve("etc/claude-code"),
        policy = PlatformPolicy("Linux"),
    )

    private fun seedShim(home: Path) {
        val share = home.resolve(".local").resolve("share").resolve("splice")
        Files.createDirectories(share)
        Files.writeString(share.resolve("splice-launch"), "#!/usr/bin/env bash\n")
    }

    private fun <T> withHome(home: Path, block: () -> T): T = UserHome.within(home) { block() }

    private fun captureStdout(block: () -> Unit): String {
        val buf = ByteArrayOutputStream()
        val prev = System.out
        System.setOut(PrintStream(buf, true))
        return try {
            block()
            buf.toString()
        } finally {
            System.setOut(prev)
        }
    }
}
