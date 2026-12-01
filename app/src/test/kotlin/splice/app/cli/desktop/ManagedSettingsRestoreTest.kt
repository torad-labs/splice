// Regression tests for preserving and restoring pre-existing managed-settings keys across install/uninstall.
package splice.app.cli.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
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
import java.io.IOException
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
    fun `failed launcher upgrade still restores the original admin policy when uninstalling the old launcher`() {
        Files.createDirectories(platformDir)
        val original = """{"processWrapper":"/opt/corp/wrapper","parentSettingsBehavior":"first-wins","org":true}"""
        Files.writeString(managedFile, original)
        val initial = installer(directWritable = true)
        assertTrue(initial.install(launch) is ManagedInstallResult.Installed)

        val denied = installer(directWritable = false, runner = PrivilegeRunner { PrivilegeExit(1, "denied") })
        assertTrue(denied.install(state.resolve("moved/desktop-launch")) is ManagedInstallResult.Failed)
        assertTrue(initial.uninstall(launch) is ManagedUninstallResult.Uninstalled)
        assertEquals(Json.parseToJsonElement(original), Json.parseToJsonElement(Files.readString(managedFile)))
    }

    @Test
    fun `interrupted upgrade after the policy switches restores admin policy from the new launcher`() {
        Files.createDirectories(platformDir)
        val original = """{"processWrapper":"/opt/corp/wrapper","parentSettingsBehavior":null,"org":true}"""
        Files.writeString(managedFile, original)
        assertTrue(installer(directWritable = true).install(launch) is ManagedInstallResult.Installed)

        val moved = state.resolve("moved/desktop-launch")
        val lostResult = PrivilegeRunner { command ->
            val staged = Path.of(command[command.indexOf("_") + 2])
            Files.writeString(managedFile, Files.readString(staged))
            throw IOException("lost sudo result after the policy write")
        }
        val interrupted = installer(directWritable = false, runner = lostResult)
        assertTrue(interrupted.install(moved) is ManagedInstallResult.Failed)
        assertTrue(installer(directWritable = true).uninstall(moved) is ManagedUninstallResult.Uninstalled)
        assertEquals(Json.parseToJsonElement(original), Json.parseToJsonElement(Files.readString(managedFile)))
    }

    @Test
    fun `an unrelated replacement is not owned by either side of a launcher move`() {
        val inst = installer(directWritable = true)
        val moved = state.resolve("moved/desktop-launch")
        assertTrue(inst.install(launch) is ManagedInstallResult.Installed)
        assertTrue(inst.install(moved) is ManagedInstallResult.Installed)
        val third = "/opt/corp/new-wrapper"
        val replacement = """{"processWrapper":"$third","parentSettingsBehavior":"merge","org":true}"""
        Files.writeString(managedFile, replacement)

        for (candidate in listOf(launch, moved, Path.of(third))) {
            assertEquals(ManagedUninstallResult.NotInstalled, inst.uninstall(candidate))
            assertEquals(replacement, Files.readString(managedFile))
        }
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

    @Test
    fun `concurrent installs sharing one state directory can each restore their policy`() = runTest {
        val targets = (1..8).map { n ->
            val folder = Files.createDirectories(tmp.resolve("policy-$n"))
            val file = folder.resolve("managed-settings.json")
            val original = """{"processWrapper":"/org/$n","policy":$n}"""
            Files.writeString(file, original)
            Triple(installer(directWritable = true, folder = folder), file, Json.parseToJsonElement(original))
        }
        targets.map { (inst, _, _) -> async(Dispatchers.IO) { inst.install(launch) } }.awaitAll()
            .forEach { assertTrue(it is ManagedInstallResult.Installed, it.toString()) }
        targets.map { (inst, file, original) ->
            async(Dispatchers.IO) {
                assertTrue(inst.uninstall(launch) is ManagedUninstallResult.Uninstalled)
                assertEquals(original, Json.parseToJsonElement(Files.readString(file)))
            }
        }.awaitAll()
        assertFalse(Files.exists(state.resolve("managed-settings-prior.json")))
    }

    private fun installer(
        directWritable: Boolean,
        runner: PrivilegeRunner = PrivilegeRunner { error("unexpected sudo call: $it") },
        folder: Path = platformDir,
    ): ManagedSettingsInstaller = ManagedSettingsInstaller(
        env = env,
        osName = "Linux",
        managed = ManagedSettings("Linux", platformDir = folder, policy = PlatformPolicy("Linux")),
        runner = runner,
        timestamp = BackupTimestamp { "20261129-050000" },
        directWritable = DirectWritableProbe { directWritable },
        stateDir = state,
    )
}
