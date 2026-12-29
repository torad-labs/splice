// `splice desktop on` and `splice launch claude-desktop` automatic Code-tab wrapper installation:
// merges managed settings without a separate 3-option menu, writes directly when writable (even non-interactively),
// and falls back to exact manual commands when privileges are unavailable without blocking on sudo.
package splice.setup.desktop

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
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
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
import splice.setup.wizard.SetupAgyCheck
import splice.setup.wizard.SetupManagedPolicy
import splice.terminal.ChoicePrompt
import java.nio.file.Files
import java.nio.file.Path

class DesktopOnManagedInstallTest(@param:TempDir private val home: Path) {
    private val state = home.resolve("state")
    private val share = home.resolve("share")
    private val platformDir = home.resolve("etc/claude-code")
    private val managed = ManagedSettings("Linux", platformDir = platformDir, policy = PlatformPolicy("Linux"))
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "XDG_CONFIG_HOME" -> home.resolve("config").toString()
            "SPLICE_STATE_DIR" -> state.toString()
            "SPLICE_SHARE_DIR" -> share.toString()
            else -> null
        }
    }
    private val noRestart = DaemonRestart { error("this test restarts no daemon") }

    @Test
    fun `desktop on installs and merges Code-tab wrapper automatically without a separate menu`() = inHome {
        Files.createDirectories(platformDir)
        Files.writeString(platformDir.resolve("managed-settings.json"), """{"orgPolicyKey":"keep"}""")
        withMockOnServer { portEnv ->
            val out = mutableListOf<String>()
            val cmd = onCommand(portEnv, out, policyInstaller(portEnv, directWritable = true), isTerminal = true)
            assertEquals(0, cmd.run(listOf("on")), out.toString())
            val merged = Files.readString(platformDir.resolve("managed-settings.json"))
            assertTrue("\"orgPolicyKey\": \"keep\"" in merged, merged)
            assertTrue("\"processWrapper\"" in merged, merged)
            assertTrue("\"parentSettingsBehavior\": \"merge\"" in merged, merged)
            Files.list(platformDir).use { files -> assertTrue(files.anyMatch { ".splice-backup-" in it.toString() }) }
            assertFalse(out.any { "Skip for now" in it }, out.toString())
        }
    }

    @Test
    fun `declining to replace the default Desktop leaves seatd out and promises nothing it would undo`() = inHome {
        withMockOnServer { portEnv ->
            val out = mutableListOf<String>()
            val asked = EnvReader { key -> if (key == "SPLICE_SEATD") "yes" else portEnv(key) }
            val seatd = SeatdRehearsal(asked).installer()
            val installer = policyInstaller(asked, directWritable = true)
            val cmd = onCommand(asked, out, installer, isTerminal = true, seatd, DesktopConfirm { false })
            assertEquals(1, cmd.run(listOf("on", "--replace-default")), out.toString())
            assertTrue(out.any { "nothing was changed" in it }, out.toString())
            assertNull(seatd.installed(), out.toString())
            assertFalse(out.any { "stay untouched" in it }, out.toString())
        }
    }

    @Test
    fun `desktop on --yes non-interactive prints manual commands without sudo when locked`() = inHome {
        withMockOnServer { portEnv ->
            val out = mutableListOf<String>()
            val cmd = onCommand(portEnv, out, policyInstaller(portEnv, directWritable = false), isTerminal = false)
            assertEquals(0, cmd.run(listOf("on", "--yes")), out.toString())
            assertFalse(Files.exists(platformDir.resolve("managed-settings.json")))
            assertTrue(out.any { "splice desktop wrapper --install" in it }, out.toString())
        }
    }

    @Test
    fun `desktop on exits 1 and warns about missing Code-tab wrapper when interactive sudo fails`() = inHome {
        withMockOnServer { portEnv ->
            val out = mutableListOf<String>()
            val declined = PrivilegeRunner { PrivilegeExit(1, "sudo declined") }
            val installer = policyInstaller(portEnv, directWritable = false, declined)
            val cmd = onCommand(portEnv, out, installer, isTerminal = true)
            assertEquals(1, cmd.run(listOf("on", "--yes")), out.toString())
            assertTrue(out.any { "Code-tab wrapper was not installed" in it }, out.toString())
            assertTrue(out.any { "splice desktop wrapper --install" in it }, out.toString())
        }
    }

    @Test
    fun `desktop on --yes non-interactive installs directly when managed settings path is writable`() = inHome {
        withMockOnServer { portEnv ->
            val out = mutableListOf<String>()
            val cmd = onCommand(portEnv, out, policyInstaller(portEnv, directWritable = true), isTerminal = false)
            assertEquals(0, cmd.run(listOf("on", "--yes")), out.toString())
            assertTrue(Files.isRegularFile(platformDir.resolve("managed-settings.json")), out.toString())
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `SideBySideDesktop installs Code-tab wrapper automatically without a separate menu`() = inHome {
        val binDir = Files.createDirectories(home.resolve("bin"))
        val claudeBin = binDir.resolve("claude-desktop").also { Files.writeString(it, "#!/bin/sh\n") }
        assertTrue(claudeBin.toFile().setExecutable(true))
        val pathEnv = EnvReader { key -> if (key == "PATH") binDir.toString() else env(key) }
        val out = mutableListOf<String>()
        val output = TerminalOutput { out += it }
        val failOnPrompt = ChoicePrompt(output, { true }) {
            error("side-by-side wrapper install must not show a separate menu")
        }
        var started = false
        val sideBySide = SideBySideDesktop(
            env = pathEnv,
            out = output,
            err = output,
            daemon = DaemonUp { true },
            osName = "Linux",
            starter = DesktopProcessStarter { _, _ -> 0.also { started = true } },
            ui = SideBySideUi(
                stdin = StreamTerminal { true },
                recovery = failOnPrompt,
                managedPolicy = SetupManagedPolicy(
                    pathEnv,
                    output,
                    failOnPrompt,
                    managed,
                    policyInstaller(pathEnv, directWritable = true),
                ),
                terminalFallback = TerminalClaudeFallback { error("not expected") },
            ),
        )
        DesktopFixtures.within(home.resolve("no-managed.json")) {
            assertEquals(0, sideBySide.launch(emptyList()), out.toString())
        }
        assertTrue(started)
        assertTrue(Files.isRegularFile(platformDir.resolve("managed-settings.json")), out.toString())
        assertFalse(out.any { "Skip for now" in it }, out.toString())
    }

    @Test
    fun `a plain bypass gateway leaves native Claude Code and user hooks alone`() = inHome {
        val settings = Files.createDirectories(home.resolve(".claude")).resolve("settings.json")
        val guard = """{"matcher":"*","hooks":[{"type":"command","command":"guard"}]}"""
        val toml = Files.createDirectories(home.resolve("config/splice")).resolve("splice.toml")
        Files.writeString(toml, "desktop.code_launcher = \"native\"")
        val hooks = """{"permissions":{"defaultMode":"bypassPermissions"},"hooks":{"PreToolUse":[$guard]}}"""
        Files.writeString(settings, hooks)
        withMockOnServer { portEnv ->
            val out = mutableListOf<String>()
            val cmd = onCommand(portEnv, out, policyInstaller(portEnv, directWritable = true), isTerminal = false)
            assertEquals(0, cmd.run(listOf("on", "--yes")), out.toString())
            assertFalse(Files.exists(platformDir.resolve("managed-settings.json")), out.toString())
            assertEquals(hooks, Files.readString(settings))
        }
    }

    private fun onCommand(
        portEnv: EnvReader,
        out: MutableList<String>,
        installer: ManagedSettingsInstaller,
        isTerminal: Boolean,
        seatd: SeatdCompanion = installedSeatd(portEnv),
        confirm: DesktopConfirm = DesktopConfirm { true },
    ): DesktopCommand {
        val output = TerminalOutput { out += it }
        val recovery = ChoicePrompt(output, { isTerminal }) {
            error("wrapper install must not prompt with a separate menu")
        }
        return DesktopCommand(
            env = portEnv,
            host = TestHost.host.copy(
                out = output,
                err = output,
                daemon = DaemonUp { true },
                restart = noRestart,
            ),
            stdin = StreamTerminal { isTerminal },
            confirm = confirm,
            seatd = seatd,
            hooks = DesktopCommandHooks(
                recovery = recovery,
                managedPolicy = SetupManagedPolicy(portEnv, output, recovery, managed, installer),
                agyCheck = SetupAgyCheck(portEnv, output, recovery, managed = managed, restart = noRestart),
            ),
        )
    }

    private fun installedSeatd(reader: EnvReader) = SeatdRehearsal(reader).installer().also {
        assertTrue(it.install() is SeatdInstaller.Result.Installed)
    }

    private fun policyInstaller(
        reader: EnvReader,
        directWritable: Boolean,
        runner: PrivilegeRunner = PrivilegeRunner { error("unexpected sudo call: $it") },
    ): ManagedSettingsInstaller = ManagedSettingsInstaller(
        env = reader,
        osName = "Linux",
        managed = managed,
        runner = runner,
        timestamp = BackupTimestamp { "20261129-050000" },
        directWritable = DirectWritableProbe { directWritable },
        stateDir = state,
    )

    private suspend fun withMockOnServer(block: suspend (EnvReader) -> Unit) {
        val reply = """{"said":"Claude Desktop is set up","default_from":"claude-sonnet"}"""
        DesktopControlServer(state, env).answering("/api/desktop/on", reply, block)
    }

    private fun inHome(block: suspend () -> Unit) = UserHome.within(home) { runTest { block() } }
}
