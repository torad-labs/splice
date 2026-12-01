// Regression tests for preserving and restoring pre-existing managed-settings keys across install/uninstall.
package splice.app.cli.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.setup.DesktopPrograms
import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

class ManagedSettingsRestoreTest(@param:TempDir private val tmp: Path) {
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
    fun `revert restores pre-existing admin processWrapper, parentSettingsBehavior, and org keys verbatim`() {
        Files.createDirectories(platformDir)
        val original = """{"processWrapper":"/opt/corp/claude-wrapper","parentSettingsBehavior":"first-wins",""" +
            """"permissions":{"deny":["Bash(rm:*)"]},"env":{"CORP":"yes"}}"""
        Files.writeString(managedFile, original)

        val inst = installer(directWritable = true)
        assertTrue(inst.install(launch) is ManagedInstallResult.Installed)
        val installedObj = Json.parseToJsonElement(Files.readString(managedFile)).jsonObject
        assertEquals(launch.toString(), installedObj.getValue("processWrapper").jsonPrimitive.content)
        assertEquals("merge", installedObj.getValue("parentSettingsBehavior").jsonPrimitive.content)

        val result = inst.uninstall(launch)
        assertTrue(result is ManagedUninstallResult.Uninstalled, result.toString())
        val reverted = result as ManagedUninstallResult.Uninstalled
        assertFalse(reverted.removedFile)
        assertTrue(reverted.restoredPrior)
        assertTrue(Files.exists(managedFile))

        val restored = Json.parseToJsonElement(Files.readString(managedFile)).jsonObject
        assertEquals("/opt/corp/claude-wrapper", restored.getValue("processWrapper").jsonPrimitive.content)
        assertEquals("first-wins", restored.getValue("parentSettingsBehavior").jsonPrimitive.content)
        assertEquals("yes", restored.getValue("env").jsonObject.getValue("CORP").jsonPrimitive.content)
        assertEquals(
            listOf("Bash(rm:*)"),
            restored.getValue("permissions").jsonObject.getValue("deny").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `revert restores admin processWrapper-only file instead of deleting it`() {
        Files.createDirectories(platformDir)
        Files.writeString(managedFile, """{"processWrapper":"/opt/corp/only-wrapper"}""")

        val inst = installer(directWritable = true)
        assertTrue(inst.install(launch) is ManagedInstallResult.Installed)

        val result = inst.uninstall(launch)
        assertTrue(result is ManagedUninstallResult.Uninstalled, result.toString())
        val reverted = result as ManagedUninstallResult.Uninstalled
        assertFalse(reverted.removedFile, "pre-existing admin wrapper file must not be deleted")
        assertTrue(reverted.restoredPrior)
        assertTrue(Files.exists(managedFile))

        val restored = Json.parseToJsonElement(Files.readString(managedFile)).jsonObject
        assertEquals(setOf("processWrapper"), restored.keys)
        assertEquals("/opt/corp/only-wrapper", restored.getValue("processWrapper").jsonPrimitive.content)
    }

    @Test
    fun `re-installing with a moved Splice launcher preserves the original admin wrapper for revert`() {
        Files.createDirectories(platformDir)
        Files.writeString(managedFile, """{"processWrapper":"/opt/corp/original-wrapper"}""")

        val inst = installer(directWritable = true)
        assertTrue(inst.install(launch) is ManagedInstallResult.Installed)
        val movedLaunch = state.resolve("moved/desktop-launch")
        assertTrue(inst.install(movedLaunch) is ManagedInstallResult.Installed)

        val result = inst.uninstall(movedLaunch)
        assertTrue(result is ManagedUninstallResult.Uninstalled, result.toString())
        val restored = Json.parseToJsonElement(Files.readString(managedFile)).jsonObject
        assertEquals("/opt/corp/original-wrapper", restored.getValue("processWrapper").jsonPrimitive.content)
    }

    @Test
    fun `revert on pre-existing file without processWrapper keeps org keys and removes Splice additions`() {
        Files.createDirectories(platformDir)
        Files.writeString(managedFile, """{"env":{"CORP":"yes"},"permissions":{"deny":["Bash(rm:*)"]}}""")

        val inst = installer(directWritable = true)
        assertTrue(inst.install(launch) is ManagedInstallResult.Installed)

        val result = inst.uninstall(launch)
        assertTrue(result is ManagedUninstallResult.Uninstalled, result.toString())
        val reverted = result as ManagedUninstallResult.Uninstalled
        assertFalse(reverted.removedFile)
        assertFalse(reverted.restoredPrior)
        assertTrue(Files.exists(managedFile))

        val remaining = Json.parseToJsonElement(Files.readString(managedFile)).jsonObject
        assertFalse("processWrapper" in remaining, remaining.toString())
        assertFalse("parentSettingsBehavior" in remaining, remaining.toString())
        assertEquals("yes", remaining.getValue("env").jsonObject.getValue("CORP").jsonPrimitive.content)
        assertEquals(
            listOf("Bash(rm:*)"),
            remaining.getValue("permissions").jsonObject.getValue("deny").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `revert removes fresh file created by Splice and cleans up prior record`() {
        val inst = installer(directWritable = true)
        assertTrue(inst.install(launch) is ManagedInstallResult.Installed)
        assertTrue(Files.exists(managedFile))
        assertTrue(Files.exists(state.resolve("managed-settings-prior.json")))

        val result = inst.uninstall(launch)
        assertTrue(result is ManagedUninstallResult.Uninstalled, result.toString())
        val removed = result as ManagedUninstallResult.Uninstalled
        assertTrue(removed.removedFile)
        assertFalse(removed.restoredPrior)
        assertFalse(Files.exists(managedFile))
        assertFalse(Files.exists(state.resolve("managed-settings-prior.json")))
    }

    @Test
    fun `sudo install and revert stages restored admin processWrapper rather than deleting file`() {
        Files.createDirectories(state)
        Files.createDirectories(platformDir)
        Files.writeString(managedFile, """{"processWrapper":"/opt/corp/sudo-wrapper","orgFlag":true}""")
        val stagedRewrites = mutableListOf<String>()
        val runner = PrivilegeRunner { cmd ->
            val marker = cmd.indexOf("_")
            if (cmd.size > marker + 2) {
                val staged = Path.of(cmd[marker + 2])
                if (Files.isRegularFile(staged)) {
                    val content = Files.readString(staged)
                    stagedRewrites += content
                    Files.writeString(managedFile, content)
                }
            }
            PrivilegeExit(0, "")
        }

        val inst = installer(directWritable = false, runner = runner)
        assertTrue(inst.install(launch) is ManagedInstallResult.Installed)
        val result = inst.uninstall(launch)
        assertTrue(result is ManagedUninstallResult.Uninstalled, result.toString())
        val reverted = result as ManagedUninstallResult.Uninstalled
        assertTrue(reverted.usedSudo)
        assertFalse(reverted.removedFile)
        assertTrue(reverted.restoredPrior)
        val restored = Json.parseToJsonElement(stagedRewrites.last()).jsonObject
        assertEquals("/opt/corp/sudo-wrapper", restored.getValue("processWrapper").jsonPrimitive.content)
        assertEquals("true", restored.getValue("orgFlag").jsonPrimitive.content)
        assertFalse("parentSettingsBehavior" in restored, restored.toString())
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
