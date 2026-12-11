// Dirty-state host scenario matrix covering real-world upgrade, ownership, dynamic wrapper, seatd, and Desktop seams.
package splice.app.desktop.setup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.capability.SeatdRefresh
import splice.app.cli.desktop.BackupTimestamp
import splice.app.cli.desktop.DirectWritableProbe
import splice.app.cli.desktop.ManagedInstallResult
import splice.app.cli.desktop.ManagedSettingsInstaller
import splice.app.cli.desktop.ManagedSettingsPriorStore
import splice.app.cli.desktop.PrivilegeExit
import splice.app.cli.desktop.PrivilegeRunner
import splice.app.cli.hook.StreamTerminal
import splice.app.cli.setup.ManagedPolicyOutcome
import splice.app.cli.setup.SetupManagedPolicy
import splice.app.cli.setup.SetupRecovery
import splice.app.desktop.record.DesktopRecords
import splice.app.desktop.setup.launcher.LauncherTemplates
import splice.app.seatd.SeatdChoice
import splice.app.seatd.SeatdConsent
import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.client.desktop.DesktopAppConfig
import splice.core.config.InstallPaths
import splice.core.install.SeatdOnMachine
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import java.nio.file.Files
import java.nio.file.Path

class HostScenarioMatrixTest(@param:TempDir private val tmp: Path) {
    private val home = tmp.resolve("home")
    private val xdgConfig = home.resolve(".config")
    private val state = tmp.resolve("state")
    private val share = tmp.resolve("share")
    private val bin = home.resolve(".local/bin")
    private val sysRoot = tmp.resolve("sysroot")
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "XDG_CONFIG_HOME" -> xdgConfig.toString()
            "SPLICE_STATE_DIR" -> state.toString()
            "SPLICE_SHARE_DIR" -> share.toString()
            "SPLICE_BIN_DIR" -> bin.toString()
            "SPLICE_SYSTEM_ROOT" -> sysRoot.toString()
            "PATH" -> "/usr/bin:/bin"
            else -> null
        }
    }

    @Test
    fun `S1 regular 3p profile beside isolated Claude Splice reports SIDE_BY_SIDE and leaves primary untouched`() =
        DesktopManagedPolicy.within(tmp.resolve("no-managed.json")) {
            val primaryLib = xdgConfig.resolve("Claude-3p/configLibrary")
            Files.createDirectories(primaryLib)
            val originalMeta = """{"appliedId":"realinfer","entries":[{"id":"realinfer","name":"RealInfer"}]}"""
            Files.writeString(primaryLib.resolve("_meta.json"), originalMeta)
            Files.writeString(primaryLib.resolve("realinfer.json"), """{"inferenceProvider":"gateway"}""")

            val records = DesktopRecords(state.resolve("desktop.json")) {}
            val library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"))
            val app = DesktopAppMode(records, library, DesktopPrograms(state, env))
            app.putInIsolated("http://127.0.0.1:3096/door")
            records.update { it.copy(on = true) }

            assertEquals(DesktopMode.SIDE_BY_SIDE, app.mode())
            assertEquals(originalMeta, Files.readString(primaryLib.resolve("_meta.json")))
        }

    @Test
    fun `S2 automatic managed-policy install never clobbers a foreign processWrapper`() {
        val platformDir = tmp.resolve("etc/claude-code")
        Files.createDirectories(platformDir)
        val managedFile = platformDir.resolve("managed-settings.json")
        val original = """{"processWrapper":"/home/alice/.local/bin/claude-door-launcher","org":true}"""
        Files.writeString(managedFile, original)

        val managed = ManagedSettings("Linux", platformDir = platformDir, policy = PlatformPolicy("Linux"))
        val installer = ManagedSettingsInstaller(
            env = env,
            osName = "Linux",
            managed = managed,
            directWritable = DirectWritableProbe { true },
            timestamp = BackupTimestamp { "20261210-120000" },
            stateDir = state,
        )
        val lines = mutableListOf<String>()
        val out = TerminalOutput { lines += it }
        val policy = SetupManagedPolicy(env, out, SetupRecovery(out, StreamTerminal { false }), managed, installer)
        val launch = DesktopPrograms(state, env).launch

        val outcome = policy.install(launch, allowSudo = false)

        assertEquals(ManagedPolicyOutcome.MANUAL_SHOWN, outcome)
        assertEquals(original, Files.readString(managedFile))
        assertTrue(lines.any { "claude-door-launcher" in it }, lines.toString())
    }

    @Test
    fun `S3 failed sudo rolls back priorStore receipt when managed-settings was not changed`() {
        val platformDir = tmp.resolve("etc/claude-code")
        Files.createDirectories(platformDir)
        val managedFile = platformDir.resolve("managed-settings.json")
        Files.writeString(managedFile, """{"org":true}""")

        val managed = ManagedSettings("Linux", platformDir = platformDir, policy = PlatformPolicy("Linux"))
        val installer = ManagedSettingsInstaller(
            env = env,
            osName = "Linux",
            managed = managed,
            runner = PrivilegeRunner { PrivilegeExit(1, "sudo: cancelled") },
            directWritable = DirectWritableProbe { false },
            timestamp = BackupTimestamp { "20261210-120000" },
            stateDir = state,
        )
        val launch = DesktopPrograms(state, env).launch

        val result = installer.install(launch, allowSudo = true)

        assertTrue(result is ManagedInstallResult.Failed, result.toString())
        assertNull(ManagedSettingsPriorStore(state).find(managedFile))
    }

    @Test
    fun `S4 takeOutIsolated cleans helpers and isolated Splice entry while preserving unrelated profiles`() =
        DesktopManagedPolicy.within(tmp.resolve("no-managed.json")) {
            val records = DesktopRecords(state.resolve("desktop.json")) {}
            val library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"))
            val programs = DesktopPrograms(state, env)
            val app = DesktopAppMode(records, library, programs)
            app.putInIsolated("http://127.0.0.1:3096/door")
            records.update { it.copy(on = true) }

            assertTrue(Files.exists(programs.launch))
            assertTrue(Files.exists(programs.credential))
            assertTrue(library.isolated.applies(SIDE_BY_SIDE_CONFIG_ID))

            app.takeOut(includeIsolated = true)

            assertFalse(Files.exists(programs.launch))
            assertFalse(Files.exists(programs.credential))
            assertFalse(library.isolated.applies(SIDE_BY_SIDE_CONFIG_ID))
        }

    @Test
    fun `S5 desktop-launch resolves fresh seatd at lay time and falls back to pinned store if external is removed`() {
        val programs = DesktopPrograms(state, env)
        val pinnedDir = checkNotNull(InstallPaths(envReader = env).seatdBin).parent
        executable(pinnedDir.resolve("seatd"), "#!/bin/sh\nexit 0\n")
        executable(pinnedDir.resolve("seatd-pipe"), "#!/bin/sh\nprintf 'store-pipe\\n'\n")

        val externalDir = home.resolve(".local/bin")
        executable(externalDir.resolve("seatd"), "#!/bin/sh\nexit 0\n")
        executable(externalDir.resolve("seatd-pipe"), "#!/bin/sh\nprintf 'external-pipe\\n'\n")

        // Constructed before external seatd existed; lay() must still pick up external seatd.
        programs.lay("http://127.0.0.1:3096/door")
        assertEquals("external-pipe", runShell(programs.launch, "dummy-claude"))

        // Deleting external seatd later must seamlessly fall back to Splice's pinned store pipe.
        Files.delete(externalDir.resolve("seatd-pipe"))
        Files.delete(externalDir.resolve("seatd"))
        assertEquals("store-pipe", runShell(programs.launch, "dummy-claude"))

        // desktop-credential prefers installed $BIN_DIR/splice over baked JVM/jar path.
        executable(bin.resolve("splice"), "#!/bin/sh\nprintf 'from-live-splice:%s\\n' \"\$*\"\n")
        assertEquals("from-live-splice:desktop credential", runShell(programs.credential))
    }

    @Test
    fun `S7 external seatd suppresses store refresh and newer store version stays ready after rollback`() {
        SeatdConsent(env).save(SeatdChoice.OPTED_IN)
        val externalSeatd = executable(bin.resolve("seatd"), "#!/bin/sh\nexit 0\n")
        executable(bin.resolve("seatd-pipe"), "#!/bin/sh\nexit 0\n")
        var installCalled = false
        val fakeCompanion = object : SeatdCompanion {
            override fun onMachine(): SeatdOnMachine.Found =
                SeatdOnMachine.Found(externalSeatd, bin.resolve("seatd-pipe"), ours = false, version = null)
            override fun installed(): SeatdInstaller.Location? = null
            override fun current(): Boolean = false
            override fun hasInstallation(): Boolean = true
            override fun install(retryCommand: String): SeatdInstaller.Result {
                installCalled = true
                error("should not download into store when external seatd wins")
            }
        }

        assertNull(SeatdRefresh(env, fakeCompanion).run())
        assertFalse(installCalled)

        // After a Splice rollback, a newer store version (9.9.9) stays ready without forcing downgrade.
        Files.delete(bin.resolve("seatd"))
        Files.delete(bin.resolve("seatd-pipe"))
        val newerDir = share.resolve("seatd/9.9.9")
        executable(newerDir.resolve("seatd"), "#!/bin/sh\nexit 0\n")
        Files.createSymbolicLink(newerDir.resolve("seatd-pipe"), Path.of("seatd"))
        val realInstaller = SeatdInstaller(env)
        assertTrue(realInstaller.ready())
        assertTrue(realInstaller.current())
    }

    @Test
    fun `S10 refreshBeside heals isolated Claude Splice config when control_port changes`() =
        DesktopManagedPolicy.within(tmp.resolve("no-managed.json")) {
            val records = DesktopRecords(state.resolve("desktop.json")) {}
            val library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"))
            val app = DesktopAppMode(records, library, DesktopPrograms(state, env))
            app.putInIsolated("http://127.0.0.1:3096/door")
            records.update { it.copy(on = true) }

            val changed = app.refreshed("http://127.0.0.1:4199/door")

            assertTrue(changed)
            val updated = Json.parseToJsonElement(
                Files.readString(library.isolated.config.file(SIDE_BY_SIDE_CONFIG_ID)),
            ).jsonObject
            assertEquals(
                "http://127.0.0.1:4199/door",
                updated.getValue("inferenceGatewayBaseUrl").jsonPrimitive.content,
            )
        }

    @Test
    fun `S12 DesktopProfileSync honors CLAUDE_CONFIG_DIR and Linux desktop Exec quotes paths with spaces`() {
        val customClaude = tmp.resolve("custom-claude")
        val skillDir = customClaude.resolve("skills/my-skill")
        Files.createDirectories(skillDir)
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: my-skill\ndescription: Custom\n---\nBody\n")

        val customEnv = EnvReader { key ->
            if (key == "CLAUDE_CONFIG_DIR") customClaude.toString() else env(key)
        }
        val targetAppData = tmp.resolve("target/Claude-3p")
        val pluginDir = targetAppData.resolve("local-agent-mode-sessions/skills-plugin/org/acct")
        Files.createDirectories(pluginDir)
        Files.writeString(pluginDir.resolve("manifest.json"), """{"skills":[]}""")

        val changed = DesktopProfileSync(customEnv, osName = "Linux", home = home).syncInto(targetAppData)

        assertTrue(changed)
        assertTrue(Files.isRegularFile(pluginDir.resolve("skills/my-skill/SKILL.md")))

        val entry = LauncherTemplates.linuxDesktopEntry(Path.of("/home/alice smith/.local/bin/splice"))
        assertTrue("""Exec="/home/alice smith/.local/bin/splice" launch claude-desktop %U""" in entry, entry)
    }

    private fun executable(path: Path, body: String): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, body)
        check(path.toFile().setExecutable(true))
        return path
    }

    private fun runShell(script: Path, vararg args: String): String {
        val proc = ProcessBuilder(listOf(script.toString()) + args).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText().trim()
        assertEquals(0, proc.waitFor(), output)
        return output
    }
}
