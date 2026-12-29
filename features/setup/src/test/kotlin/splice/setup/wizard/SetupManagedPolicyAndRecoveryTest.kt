// Guided managed-policy setup, agy <-> CCD readiness checks, zero dead-end recovery menus across
// DesktopCommand / SideBySideDesktop / SetupCommand / SetupUpdate, and non-TTY determinism.
package splice.setup.wizard

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.core.config.UserHome
import splice.core.terminal.GREEN
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.desktop.setup.DesktopMode
import splice.desktop.setup.DesktopPrograms
import splice.desktop.testing.DesktopFixtures
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.lifecycle.seatd.SeatdRehearsal
import splice.sessions.command.hook.StreamTerminal
import splice.setup.DaemonUp
import splice.setup.TestHost
import splice.setup.beside.DesktopProcessStarter
import splice.setup.beside.SideBySideDesktop
import splice.setup.beside.SideBySideUi
import splice.setup.beside.TerminalClaudeFallback
import splice.setup.capability.Capabilities
import splice.setup.capability.DesktopFacts
import splice.setup.capability.HarnessFacts
import splice.setup.capability.HubFacts
import splice.setup.capability.WrapperSettings
import splice.setup.desktop.BackupTimestamp
import splice.setup.desktop.DesktopCommand
import splice.setup.desktop.DesktopCommandHooks
import splice.setup.desktop.DesktopConfirm
import splice.setup.desktop.DirectWritableProbe
import splice.setup.desktop.ManagedSettingsInstaller
import splice.setup.desktop.PrivilegeRunner
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.terminal.Choice
import splice.terminal.ChoicePrompt
import splice.terminal.ConfirmPrompt
import splice.terminal.LineReader
import splice.terminal.MultiSelectOutcome
import splice.terminal.Spinner
import splice.terminal.WizardFrame
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

class SetupManagedPolicyAndRecoveryTest(@param:TempDir private val home: Path) {
    private val state = home.resolve("state")
    private val share = home.resolve("share")
    private val platformDir = home.resolve("etc/claude-code")
    private val managed = ManagedSettings("Linux", platformDir = platformDir, policy = PlatformPolicy("Linux"))
    private val vars = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to home.resolve("config").toString(),
        "SPLICE_STATE_DIR" to state.toString(),
        "SPLICE_SHARE_DIR" to share.toString(),
        // This machine's own Claude Desktop is not the test's: no program is installed under this root.
        "SPLICE_LINUX_SYSTEM_ROOT" to home.resolve("system").toString(),
    )
    private val env = EnvReader { vars[it] }
    private val noRestart = DaemonRestart { error("this test restarts no daemon") }

    @Test
    fun `ChoicePrompt returns null without blocking on non-TTY and parses numbered choices on TTY`() {
        val out = mutableListOf<String>()
        val options = listOf(Choice("First"), Choice("Second"))
        val nonTty = ChoicePrompt(TerminalOutput { out += it }, { false }) {
            error("must never read stdin when non-TTY")
        }
        assertNull(nonTty.choose("Pick one:", options))
        assertTrue(out.any { "[1] First" in it } && out.any { "[2] Second" in it }, out.toString())

        val ttyBlank = ChoicePrompt(TerminalOutput {}, { true }) { "" }
        assertEquals(1, ttyBlank.choose("Pick:", options, defaultIndex = 1))
        val ttySecond = ChoicePrompt(TerminalOutput {}, { true }) { "2" }
        assertEquals(1, ttySecond.choose("Pick:", options))
    }

    @Test
    fun `SetupManagedPolicy installs via choice 1, prints manual via choice 2, and skips via choice 3`() {
        val launch = DesktopPrograms(state).launch
        val out = mutableListOf<String>()
        val installer = directPolicyInstaller()
        val showManual = SetupManagedPolicy(
            env,
            TerminalOutput { out += it },
            ChoicePrompt(TerminalOutput { out += it }, { true }) { "2" },
            managed,
            installer,
        )
        assertEquals(ManagedPolicyOutcome.MANUAL_SHOWN, showManual.offer(launch))
        assertTrue(out.any { "splice desktop wrapper --install" in it }, out.toString())

        val skipped = SetupManagedPolicy(
            env,
            TerminalOutput { out += it },
            ChoicePrompt(TerminalOutput { out += it }, { true }) { "3" },
            managed,
            installer,
        )
        assertEquals(ManagedPolicyOutcome.SKIPPED, skipped.offer(launch))

        val install = SetupManagedPolicy(
            env,
            TerminalOutput { out += it },
            ChoicePrompt(TerminalOutput { out += it }, { true }) { "1" },
            managed,
            installer,
        )
        assertEquals(ManagedPolicyOutcome.INSTALLED, install.offer(launch))
        assertTrue(Files.isRegularFile(platformDir.resolve("managed-settings.json")))
        assertEquals(ManagedPolicyOutcome.ALREADY_SET, install.offer(launch))
    }

    @Test
    fun `SetupAgyCheck verifies all four items and offers agy acp --login plus daemon restart`() = inHome {
        val agy = home.resolve("bin/agy").also {
            Files.createDirectories(it.parent)
            Files.writeString(it, "#!/bin/sh\n")
            it.toFile().setExecutable(true)
        }
        val out = mutableListOf<String>()
        var loginCalls = 0
        var restartCalls = 0
        fun check(restarts: Boolean) = SetupAgyCheck(
            env = env,
            out = TerminalOutput { out += it },
            recovery = ChoicePrompt(TerminalOutput { out += it }, { true }) { "1" },
            seatd = SeatdRehearsal(env).installer(),
            managed = managed,
            restart = DaemonRestart {
                restartCalls++
                restarts
            },
            probes = AgyProbes(
                auth = AgyAuthProbe { AgyAuthStatus.SIGNED_OUT },
                login = AgyLoginRunner {
                    loginCalls++
                    true
                },
            ),
        )
        val report = check(restarts = true).check(agy)
        assertEquals(agy, report.agyBinary)
        assertFalse(report.seatdReady)
        assertFalse(report.managedPolicyReady)
        assertTrue(report.geminiShimReady, out.toString())
        assertTrue(report.loginRan)
        assertEquals(1, loginCalls)
        assertEquals(1, restartCalls)
        assertTrue(out.any { "agy acp --login" in it }, out.toString())

        // Signed in, but the daemon still runs without it: the update has that left to say.
        val quiet = TerminalOutput {}
        val policy = SetupManagedPolicy(env, quiet, ChoicePrompt(quiet, { false }), managed)
        val checks = UpdateChecks(policy, check(restarts = false))
        val update = SetupUpdateDesktop(WizardFrame(out = StringBuilder()), DesktopOn { true }, checks)
        assertEquals(SetupUpdate.Outcome(SetupOffer.DONE, open = 1), update.agyReadiness(agy))
    }

    @Test
    fun `stopping before seatd never posts Desktop on or writes managed settings`() = desktopChoice("3", false)

    @Test
    fun `going on without seatd enables Desktop and writes managed settings`() = desktopChoice("2", true)

    private fun desktopChoice(answer: String, enabled: Boolean) = inHome {
        val postedBodies = mutableListOf<String>()
        withMockDesktopServer(
            status = 200,
            responseBody = """{"said":"Claude Desktop is set up","default_from":"claude-sonnet"}""",
            onBody = { postedBodies += it },
        ) { portEnv ->
            val out = mutableListOf<String>()
            val recovery = ChoicePrompt(TerminalOutput { out += it }, { true }) { answer }
            val cmd = DesktopCommand(
                env = portEnv,
                host = TestHost.host.copy(
                    out = TerminalOutput { out += it },
                    err = TerminalOutput { out += it },
                    daemon = DaemonUp { true },
                    restart = noRestart,
                ),
                stdin = StreamTerminal { true },
                confirm = DesktopConfirm { false },
                seatd = SeatdRehearsal(portEnv).installer(),
                hooks = DesktopCommandHooks(
                    recovery = recovery,
                    managedPolicy = SetupManagedPolicy(
                        portEnv,
                        TerminalOutput { out += it },
                        ChoicePrompt(TerminalOutput { out += it }, { false }),
                        managed,
                        directPolicyInstaller(),
                    ),
                    agyCheck = SetupAgyCheck(
                        portEnv,
                        TerminalOutput { out += it },
                        recovery,
                        seatd = SeatdRehearsal(portEnv).installer(),
                        managed = managed,
                        restart = noRestart,
                    ),
                ),
            )
            assertEquals(if (enabled) 0 else 1, cmd.run(listOf("on", "--yes")), out.toString())
            assertEquals(enabled, postedBodies.isNotEmpty())
            assertEquals(enabled, Files.exists(platformDir.resolve("managed-settings.json")))
        }
    }

    @Test
    fun `DesktopCommand offers terminal launch and blocking path when org MDM blocks Desktop`() = inHome {
        val mdmPath = "/Library/Managed Preferences/com.anthropic.claudefordesktop.plist"
        val mdmBody = """{"error":"$mdmPath: exists, so a managed configuration decides"}"""
        withMockDesktopServer(status = 409, responseBody = mdmBody) { portEnv ->
            val out = mutableListOf<String>()
            val recovery = ChoicePrompt(TerminalOutput { out += it }, { true }) { "1" }
            val cmd = desktopCommandWith(portEnv, out, recovery)
            assertEquals(1, cmd.run(listOf("on", "--yes")), out.toString())
            assertTrue(out.any { "including side-by-side profiles" in it }, out.toString())
            assertTrue(out.any { "Run: splice launch claude" in it }, out.toString())
            assertFalse(out.any { "Launch isolated side-by-side" in it }, out.toString())

            val pathOut = mutableListOf<String>()
            val showPath = ChoicePrompt(TerminalOutput { pathOut += it }, { true }) { "2" }
            val pathCmd = desktopCommandWith(portEnv, pathOut, showPath)
            assertEquals(1, pathCmd.run(listOf("on", "--yes")), pathOut.toString())
            assertTrue(pathOut.any { mdmPath in it }, pathOut.toString())
        }
    }

    @Test
    fun `SetupUpdateDesktop treats SIDE_BY_SIDE as already enabled and upgrades STANDARD without cost nag`() = inHome {
        val said = StringBuilder()
        val prompts = SetupPrompts(
            TestHost.err,
            frame = WizardFrame(
                out = said,
                ask = ConfirmPrompt { question, _ ->
                    said.appendLine(question)
                    true
                },
            ),
            spinner = Spinner(tty = false),
            hasConsole = { true },
        )
        val seatd = SeatdRehearsal(env).installer().also {
            assertTrue(it.install() is SeatdInstaller.Result.Installed)
        }
        var enabled = false
        val recovery = ChoicePrompt(TerminalOutput { said.appendLine(it) }, { false })
        val step = SetupUpdateDesktop(
            frame = prompts.frame,
            desktopOn = DesktopOn {
                enabled = true
                true
            },
            checks = UpdateChecks(
                managedPolicy = SetupManagedPolicy(
                    env,
                    TerminalOutput { said.appendLine(it) },
                    recovery,
                    managed,
                    directPolicyInstaller(),
                ),
                agyCheck = SetupAgyCheck(
                    env,
                    TerminalOutput { said.appendLine(it) },
                    recovery,
                    seatd,
                    managed,
                    noRestart,
                ),
            ),
        )
        val alreadyIsolated = DesktopFacts(
            program = Path.of("/Applications/Claude.app/Contents/MacOS/Claude"),
            mode = DesktopMode.SIDE_BY_SIDE,
            sideBySideCli = true,
            sideBySideApp = true,
        )
        assertEquals(SetupOffer.NOTHING, step.desktop(alreadyIsolated).offer, said.toString())
        assertFalse(enabled)

        val legacyStandard = alreadyIsolated.copy(mode = DesktopMode.STANDARD)
        assertEquals(SetupOffer.DONE, step.desktop(legacyStandard).offer, said.toString())
        assertTrue(enabled)
        assertTrue("older Code-tab door to Claude (Splice) gateway mode" in said, said.toString())
    }

    @Test
    fun `a refused Desktop activation reports the missing step without running setup again`() = inHome {
        val body = """{"code":"no_provider","error":"No local provider; run splice setup"}"""
        withMockDesktopServer(status = 409, responseBody = body) { portEnv ->
            val out = mutableListOf<String>()
            val recovery = ChoicePrompt(TerminalOutput { out += it }, { true }) { error("no menu") }
            val cmd = desktopCommandWith(portEnv, out, recovery)
            assertEquals(1, cmd.run(listOf("on", "--yes")), out.toString())
            assertTrue(out.any { "splice setup" in it }, out.toString())
        }
    }

    @Test
    fun `SideBySideDesktop explains missing seatd and falls back to terminal claude when binary is missing`() = inHome {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val answers = ArrayDeque(listOf("2"))
        val recovery = ChoicePrompt(TerminalOutput { out += it }, { true }) { answers.removeFirst() }
        var terminalLaunched = false
        val sideBySide = SideBySideDesktop(
            env = env,
            out = TerminalOutput { out += it },
            err = TerminalOutput { err += it },
            daemon = DaemonUp { true },
            osName = "Linux",
            starter = DesktopProcessStarter { _, _ -> error("no binary to start") },
            ui = SideBySideUi(
                stdin = StreamTerminal { true },
                recovery = recovery,
                managedPolicy = SetupManagedPolicy(env, TerminalOutput { out += it }, recovery, managed),
                terminalFallback = TerminalClaudeFallback {
                    terminalLaunched = true
                    0
                },
            ),
        )
        DesktopFixtures.within(home.resolve("no-managed.json")) {
            assertEquals(0, sideBySide.launch(emptyList()))
        }
        assertTrue(terminalLaunched, out.toString())
        assertTrue(out.any { "Without seatd" in it }, out.toString())
        assertTrue(out.any { "Launch terminal claude instead" in it }, out.toString())
    }

    @Test
    fun `SetupUpdate never hides Desktop when seatd is missing and installs seatd, Desktop, and policy`() = inHome {
        val toml = Files.createDirectories(home.resolve("config/splice")).resolve("splice.toml")
        Files.writeString(toml, "[daemon]\ncontrol_port = 3096\nauto_update = false\n")
        val launch = DesktopPrograms(state).launch.also {
            Files.createDirectories(it.parent)
            Files.writeString(it, "#!/bin/sh\n")
            it.toFile().setExecutable(true)
        }
        val said = StringBuilder()
        var desktopEnabled = false
        val prompts = SetupPrompts(
            TestHost.err,
            frame = WizardFrame(
                out = said,
                ask = ConfirmPrompt { question, _ ->
                    said.appendLine(question)
                    true
                },
            ),
            pickLaunchers = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
            spinner = Spinner(tty = false),
            hasConsole = { true },
            readLine = LineReader { "1" },
        )
        val installer = SeatdRehearsal(env).installer()
        val runner = buildUpdateRunner(prompts, installer, launch, { desktopEnabled }, { desktopEnabled = true })
        assertTrue(runner.run())
        assertTrue(desktopEnabled, said.toString())
        assertTrue(installer.installed() != null, said.toString())
        assertTrue(Files.isRegularFile(platformDir.resolve("managed-settings.json")), said.toString())
        assertTrue("${GREEN}Up to date.$RESET" in said, said.toString())
    }

    private fun buildUpdateRunner(
        prompts: SetupPrompts,
        installer: SeatdCompanion,
        launch: Path,
        isEnabled: () -> Boolean,
        markEnabled: () -> Unit,
    ): SetupUpdate {
        val out = TerminalOutput { prompts.frame.step(it) }
        val recovery = prompts.recovery()
        return SetupUpdate(
            prompts = prompts,
            env = env,
            effects = SetupEffects(
                TestHost.host,
                env,
                add = object : ProfileAdd {
                    override suspend fun invoke(name: String): Boolean = error("unused")

                    override fun checkup(env: EnvReader) = Unit
                },
                seatd = installer,
                desktop = DesktopEffects(on = DesktopOn { true }, managed = managed),
            ),
            detect = {
                val mode = if (isEnabled()) DesktopMode.APP else DesktopMode.OFF
                val desk = DesktopFacts(
                    Path.of("/usr/bin/claude-desktop"),
                    mode,
                    sideBySideCli = true,
                    sideBySideApp = true,
                    managed = WrapperSettings(managed.reading(env), launch),
                )
                val caps = Capabilities(
                    desk,
                    HarnessFacts(null, null, geminiShim = true, synced = emptySet()),
                    HubFacts(linux = true, on = false, systemd = true),
                    autoUpdate = false,
                )
                SetupFacts(emptySet(), emptySet(), openRouterKey = false, daemonUp = false, caps)
            },
            desktopOn = DesktopOn {
                markEnabled()
                true
            },
            modes = SetupModes(prompts, env, rows = ModeRows { emptyList() }),
            checks = UpdateChecks(
                managedPolicy = SetupManagedPolicy(env, out, recovery, managed, directPolicyInstaller()),
                agyCheck = SetupAgyCheck(env, out, recovery, installer, managed, noRestart),
            ),
        )
    }

    private fun directPolicyInstaller(): ManagedSettingsInstaller = ManagedSettingsInstaller(
        env = env,
        runner = PrivilegeRunner { error("this test asks for no privileges") },
        osName = "Linux",
        managed = managed,
        timestamp = BackupTimestamp { "20261129-050000" },
        directWritable = DirectWritableProbe { true },
        stateDir = state,
    )

    private fun desktopCommandWith(
        portEnv: EnvReader,
        out: MutableList<String>,
        recovery: ChoicePrompt,
    ): DesktopCommand {
        val seatd = SeatdRehearsal(portEnv).installer().also {
            if (it.installed() == null) assertTrue(it.install() is SeatdInstaller.Result.Installed)
        }
        return DesktopCommand(
            env = portEnv,
            host = TestHost.host.copy(
                out = TerminalOutput { out += it },
                err = TerminalOutput { out += it },
                daemon = DaemonUp { true },
                restart = noRestart,
            ),
            stdin = StreamTerminal { true },
            confirm = DesktopConfirm { true },
            seatd = seatd,
            hooks = DesktopCommandHooks(
                recovery = recovery,
                managedPolicy = SetupManagedPolicy(portEnv, TerminalOutput { out += it }, recovery, managed),
                agyCheck = SetupAgyCheck(
                    portEnv,
                    TerminalOutput { out += it },
                    recovery,
                    managed = managed,
                    restart = noRestart,
                ),
            ),
        )
    }

    private suspend fun withMockDesktopServer(
        status: Int,
        responseBody: String,
        onBody: (String) -> Unit = {},
        block: suspend (EnvReader) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/desktop/on") { ex ->
            onBody(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            val bytes = responseBody.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val portEnv = EnvReader { key ->
                if (key == "SPLICE_CONTROL_PORT") server.address.port.toString() else env(key)
            }
            val _ = MgmtKey(StatePaths(baseOverride = state, envReader = portEnv)).get()
            block(portEnv)
        } finally {
            server.stop(0)
        }
    }

    private fun inHome(block: suspend () -> Unit) = UserHome.within(home) { runTest { block() } }
}
