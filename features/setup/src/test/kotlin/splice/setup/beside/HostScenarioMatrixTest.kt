// Dirty-state host scenario matrix covering real-world upgrade, ownership, dynamic wrapper, seatd, and Desktop seams.
package splice.setup.beside

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.client.desktop.DesktopAppConfig
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.desktop.record.DesktopRecords
import splice.desktop.seatd.SeatdChoice
import splice.desktop.seatd.SeatdConsent
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopMode
import splice.desktop.setup.DesktopProfileSync
import splice.desktop.setup.DesktopPrograms
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.testing.DesktopFixtures
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.sessions.command.hook.StreamTerminal
import splice.setup.capability.SeatdRefresh
import splice.setup.desktop.BackupTimestamp
import splice.setup.desktop.DirectWritableProbe
import splice.setup.desktop.ManagedInstallResult
import splice.setup.desktop.ManagedSettingsInstaller
import splice.setup.desktop.ManagedSettingsPriorStore
import splice.setup.desktop.PrivilegeExit
import splice.setup.desktop.PrivilegeRunner
import splice.setup.wizard.ManagedPolicyOutcome
import splice.setup.wizard.SetupManagedPolicy
import splice.setup.wizard.SetupRecovery
import splice.storage.config.InstallPaths
import splice.storage.install.SeatdOnMachine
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
        DesktopFixtures.within(tmp.resolve("no-managed.json")) {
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
            runner = PrivilegeRunner { error("this test asks for no privileges") },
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

        // A third-party wrapper that happens to live under `<other>/state/desktop-launch` is still foreign.
        val foreignStateLaunch = tmp.resolve("third-party/state/desktop-launch")
        executable(foreignStateLaunch, "#!/bin/sh\necho third-party\n")
        val foreignJson = """{"processWrapper":"$foreignStateLaunch"}"""
        Files.writeString(managedFile, foreignJson)
        assertEquals(ManagedPolicyOutcome.MANUAL_SHOWN, policy.install(launch, allowSudo = false))
        assertEquals(foreignJson, Files.readString(managedFile))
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
        DesktopFixtures.within(tmp.resolve("no-managed.json")) {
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

            // Even when BOTH primary takeover and isolated Claude (Splice) exist, takeOut(includeIsolated = true)
            // cleans both profiles and removes helpers.
            app.putInIsolated("http://127.0.0.1:3096/door")
            app.putIn("http://127.0.0.1:3096/door")
            assertTrue(library.isolated.applies(SIDE_BY_SIDE_CONFIG_ID))
            assertTrue(app.takeOut(includeIsolated = true))
            assertFalse(library.isolated.applies(SIDE_BY_SIDE_CONFIG_ID))
            assertFalse(Files.exists(programs.launch))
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

        // desktop-credential runs SpliceSelf when Java is live and falls back to SPLICE_HEAD=splice $BIN_DIR/splice.
        val credentialText = Files.readString(programs.credential)
        assertTrue("SPLICE_HEAD=splice" in credentialText, credentialText)
        assertTrue("SPLICE_SHARE_DIR=" in credentialText, credentialText)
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

        // After a Splice rollback, a newer store version (9.9.9) stays ready AND launcherPipe() resolves it.
        Files.delete(bin.resolve("seatd"))
        Files.delete(bin.resolve("seatd-pipe"))
        val newerDir = share.resolve("seatd/9.9.9")
        executable(newerDir.resolve("seatd"), "#!/bin/sh\nexit 0\n")
        Files.createSymbolicLink(newerDir.resolve("seatd-pipe"), Path.of("seatd"))
        val realInstaller = SeatdInstaller(env)
        assertTrue(realInstaller.ready())
        assertTrue(realInstaller.current())
        assertEquals(newerDir.resolve("seatd-pipe").toRealPath(), SeatdOnMachine(env).launcherPipe()?.toRealPath())

        // Non-SemVer store subfolder (e.g. share/seatd/bin/seatd) must never crash ReleaseOrder.
        Files.delete(newerDir.resolve("seatd-pipe"))
        Files.delete(newerDir.resolve("seatd"))
        val nonSemverDir = share.resolve("seatd/bin")
        executable(nonSemverDir.resolve("seatd"), "#!/bin/sh\nexit 0\n")
        Files.createSymbolicLink(nonSemverDir.resolve("seatd-pipe"), Path.of("seatd"))
        assertFalse(realInstaller.current())
    }

    @Test
    fun `S10 refreshBeside heals isolated Claude Splice config when control_port changes`() =
        DesktopFixtures.within(tmp.resolve("no-managed.json")) {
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

        val entry = DesktopFixtures.linuxDesktopEntry(Path.of("/home/alice smith/.local/bin/splice"))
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
