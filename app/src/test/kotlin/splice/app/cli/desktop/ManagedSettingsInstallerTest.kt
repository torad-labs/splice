// ManagedSettingsInstaller + `splice desktop wrapper --install`: direct atomic write, non-destructive merge with
// timestamped backup, sudo privilege seam, drop-in fallback for org-owned/unreadable files, and manual fallback.
package splice.app.cli.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.setup.DesktopPrograms
import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

class ManagedSettingsInstallerTest(@param:TempDir private val tmp: Path) {
    private val home = tmp.resolve("home")
    private val state = tmp.resolve("state")
    private val platformDir = tmp.resolve("etc/claude-code")
    private val managedFile = platformDir.resolve("managed-settings.json")
    private val launch = DesktopPrograms(state).launch
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "SPLICE_STATE_DIR" -> state.toString()
            else -> null
        }
    }

    @Test
    fun `fresh install creates managed-settings json with processWrapper and merge policy`() {
        val installer = installer(directWritable = true)
        val result = installer.install(launch)
        assertTrue(result is ManagedInstallResult.Installed, result.toString())
        val installed = result as ManagedInstallResult.Installed
        assertEquals(managedFile, installed.file)
        assertNull(installed.backup)
        assertFalse(installed.usedSudo)
        assertFalse(installed.dropIn)
        val parsed = Json.parseToJsonElement(Files.readString(managedFile)).jsonObject
        assertEquals(launch.toString(), parsed.getValue("processWrapper").jsonPrimitive.content)
        assertEquals("merge", parsed.getValue("parentSettingsBehavior").jsonPrimitive.content)
        assertTrue(installer.install(launch) is ManagedInstallResult.AlreadyCurrent)
    }

    @Test
    fun `merge preserves all existing admin keys and creates a timestamped backup`() {
        Files.createDirectories(platformDir)
        val original = """{"permissions":{"deny":["Bash(rm:*)"]},""" +
            """"env":{"CORP":"yes"},"parentSettingsBehavior":"first-wins"}"""
        Files.writeString(managedFile, original)

        val result = installer(directWritable = true).install(launch)
        assertTrue(result is ManagedInstallResult.Installed, result.toString())
        val installed = result as ManagedInstallResult.Installed
        val backup = installed.backup
        assertNotNull(backup)
        assertEquals(platformDir.resolve("managed-settings.json.splice-backup-20261129-050000"), backup)
        assertEquals(original, Files.readString(backup!!))

        val merged = Json.parseToJsonElement(Files.readString(managedFile)).jsonObject
        assertEquals(launch.toString(), merged.getValue("processWrapper").jsonPrimitive.content)
        assertEquals("merge", merged.getValue("parentSettingsBehavior").jsonPrimitive.content)
        assertEquals("yes", merged.getValue("env").jsonObject.getValue("CORP").jsonPrimitive.content)
        assertEquals(
            listOf("Bash(rm:*)"),
            merged.getValue("permissions").jsonObject.getValue("deny").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `uses sudo runner when target is not directly writable and cleans up stage file`() {
        Files.createDirectories(state)
        Files.createDirectories(platformDir)
        Files.writeString(managedFile, """{"orgFlag":true}""")
        val commands = mutableListOf<List<String>>()
        val capturedStage = mutableListOf<String>()
        val runner = PrivilegeRunner { cmd ->
            commands += cmd
            val staged = Path.of(cmd[cmd.indexOf("_") + 2])
            capturedStage += Files.readString(staged)
            PrivilegeExit(0, "")
        }

        val result = installer(directWritable = false, runner = runner).install(launch)
        assertTrue(result is ManagedInstallResult.Installed, result.toString())
        val installed = result as ManagedInstallResult.Installed
        assertTrue(installed.usedSudo)
        assertEquals(platformDir.resolve("managed-settings.json.splice-backup-20261129-050000"), installed.backup)
        assertEquals(1, commands.size)
        assertEquals("sudo", commands.single().first())
        val merged = Json.parseToJsonElement(capturedStage.single()).jsonObject
        assertEquals("true", merged.getValue("orgFlag").jsonPrimitive.content)
        assertEquals(launch.toString(), merged.getValue("processWrapper").jsonPrimitive.content)
        assertEquals("merge", merged.getValue("parentSettingsBehavior").jsonPrimitive.content)
        assertFalse(Files.exists(state.resolve(".managed-settings-stage-20261129-050000.json")))
    }

    @Test
    fun `falls back to managed-settings d drop-in when main file is invalid JSON`() {
        val dropInDir = Files.createDirectories(platformDir.resolve("managed-settings.d"))
        Files.writeString(managedFile, "{ not valid json")

        val result = installer(directWritable = true).install(launch)
        assertTrue(result is ManagedInstallResult.Installed, result.toString())
        val installed = result as ManagedInstallResult.Installed
        assertTrue(installed.dropIn)
        assertEquals(dropInDir.resolve("99-splice.json"), installed.file)
        assertEquals("{ not valid json", Files.readString(managedFile), "corrupt/org main file is never clobbered")
        val parsed = Json.parseToJsonElement(Files.readString(installed.file)).jsonObject
        assertEquals(launch.toString(), parsed.getValue("processWrapper").jsonPrimitive.content)
        assertEquals("merge", parsed.getValue("parentSettingsBehavior").jsonPrimitive.content)
    }

    @Test
    fun `returns manual instructions when main file is unreadable and no drop-in directory exists`() {
        Files.createDirectories(platformDir)
        Files.writeString(managedFile, "{ not valid json")

        val result = installer(directWritable = true).install(launch)
        assertTrue(result is ManagedInstallResult.ManualRequired, result.toString())
        val manual = result as ManagedInstallResult.ManualRequired
        assertTrue(manual.commands.any { "splice desktop wrapper --install" in it }, manual.commands.toString())
    }

    @Test
    fun `sudo failure returns Failed with manual commands`() {
        Files.createDirectories(state)
        val runner = PrivilegeRunner { PrivilegeExit(1, "sudo: a password is required") }

        val result = installer(directWritable = false, runner = runner).install(launch)
        assertTrue(result is ManagedInstallResult.Failed, result.toString())
        val failed = result as ManagedInstallResult.Failed
        assertTrue("password is required" in failed.reason, failed.reason)
        assertTrue(failed.commands.isNotEmpty())
    }

    @Test
    fun `desktop wrapper --install exits 0 on install and 1 on failure`() {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val settings = ManagedSettings("Linux", platformDir = platformDir, policy = PlatformPolicy("Linux"))
        val okCode = UserHome.within(home) {
            DesktopWrapper(
                env,
                TerminalOutput { out += it },
                TerminalOutput { err += it },
                osName = "Linux",
                managed = settings,
                installer = installer(directWritable = true),
            ).run(listOf("--install"))
        }
        assertEquals(0, okCode, out.toString() + err.toString())
        assertTrue(out.any { "installed managed settings" in it }, out.toString())

        val failOut = mutableListOf<String>()
        val failErr = mutableListOf<String>()
        Files.deleteIfExists(managedFile)
        val failCode = UserHome.within(home) {
            DesktopWrapper(
                env,
                TerminalOutput { failOut += it },
                TerminalOutput { failErr += it },
                osName = "Linux",
                managed = settings,
                installer = installer(directWritable = false, runner = PrivilegeRunner { PrivilegeExit(1, "denied") }),
            ).run(listOf("--install"))
        }
        assertEquals(1, failCode)
        assertTrue(failErr.any { "failed to install managed settings" in it }, failErr.toString())
    }

    private fun installer(
        directWritable: Boolean,
        runner: PrivilegeRunner = PrivilegeRunner { error("unexpected sudo call: $it") },
    ): ManagedSettingsInstaller = ManagedSettingsInstaller(
        env = env,
        osName = "Linux",
        managed = ManagedSettings("Linux", platformDir = platformDir, policy = PlatformPolicy("Linux")),
        runner = runner,
        timestamp = BackupTimestamp { "20261129-050000" },
        directWritable = DirectWritableProbe { directWritable },
        stateDir = state,
    )
}
