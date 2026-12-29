// What an install or uninstall of Splice's managed keys must never do to an administrator's settings: drop an edit made
// meanwhile, write over a backup, take another program's wrapper, or say it is done when Claude Code reads otherwise.
package splice.setup.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.desktop.setup.DesktopPrograms
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class ManagedSettingsSafetyTest(@param:TempDir private val tmp: Path) {
    private val machine = ManagedMachine(tmp)
    private val launch = machine.launch
    private val receipt = machine.state.resolve("managed-settings-prior.json")

    @Test
    fun `an edit an administrator makes while sudo asks for a password is kept`() {
        machine.write("managed-settings.json", """{"org":1}""")
        val edited = """{"org":1,"permissions":{"deny":["Bash(rm:*)"]}}"""
        val sudo = CommandAfterSudo { machine.write("managed-settings.json", edited) }

        val result = machine.installer(directWritable = false, sudo).install(launch)

        assertInstanceOf(ManagedInstallResult.Installed::class.java, result, result.toString())
        val merged = json(machine.managedFile)
        assertEquals(json(edited)["permissions"], merged["permissions"])
        assertEquals(launch.toString(), merged.getValue("processWrapper").jsonPrimitive.content)
        assertEquals(listOf(edited), machine.backups())
    }

    @Test
    fun `an edit an administrator makes while sudo asks is kept by an uninstall`() {
        machine.write("managed-settings.json", """{"org":1}""")
        val installed = machine.installer(directWritable = true).install(launch)
        assertInstanceOf(ManagedInstallResult.Installed::class.java, installed, installed.toString())
        val edited = """{"org":2,"processWrapper":"$launch","parentSettingsBehavior":"merge"}"""
        val sudo = CommandAfterSudo { machine.write("managed-settings.json", edited) }

        val result = machine.installer(directWritable = false, sudo).uninstall(launch)

        assertInstanceOf(ManagedUninstallResult.Uninstalled::class.java, result, result.toString())
        assertEquals(json("""{"org":2}"""), json(machine.managedFile))
    }

    @Test
    fun `an install that can't write leaves no record of having written`() {
        Files.createDirectories(machine.platformDir)
        Files.setPosixFilePermissions(machine.platformDir, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assumeFalse(Files.isWritable(machine.platformDir), "a user that can write anything cannot show this")
            val result = machine.installer(directWritable = true).install(launch)
            assertInstanceOf(ManagedInstallResult.Failed::class.java, result, result.toString())
            assertFalse(Files.exists(receipt))
        } finally {
            Files.setPosixFilePermissions(machine.platformDir, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    @Test
    fun `two installs in the same second each put their own settings in place`() {
        machine.write("managed-settings.json", """{"org":"first"}""")
        val otherFolder = Files.createDirectories(tmp.resolve("other"))
        val otherFile = Files.writeString(otherFolder.resolve("managed-settings.json"), """{"org":"second"}""")
        val sudo = CommandAfterSudo {
            val other = machine.installer(directWritable = false, folder = otherFolder).install(launch)
            assertInstanceOf(ManagedInstallResult.Installed::class.java, other, other.toString())
        }

        val result = machine.installer(directWritable = false, sudo).install(launch)

        assertInstanceOf(ManagedInstallResult.Installed::class.java, result, result.toString())
        assertEquals("first", json(machine.managedFile).getValue("org").jsonPrimitive.content)
        assertEquals("second", json(otherFile).getValue("org").jsonPrimitive.content)
        Files.list(machine.state).use { files -> assertFalse(files.anyMatch { "stage" in it.fileName.toString() }) }
    }

    @Test
    fun `an uninstall in the same second keeps the backup of the settings from before the install`() {
        val original = """{"processWrapper":"/opt/corp/wrapper","org":1}"""
        machine.write("managed-settings.json", original)
        val installer = machine.installer(directWritable = false)

        val installed = installer.install(launch)
        assertInstanceOf(ManagedInstallResult.Installed::class.java, installed, installed.toString())
        val removed = installer.uninstall(launch)
        assertInstanceOf(ManagedUninstallResult.Uninstalled::class.java, removed, removed.toString())

        assertTrue(original in machine.backups(), machine.backups().toString())
    }

    @Test
    fun `an automatic install leaves another program's wrapper alone in whichever file sets it`() {
        val text = """{"processWrapper":"/opt/corp/wrapper"}"""
        val org = machine.write("managed-settings.d/10-org.json", text)

        val result = machine.installer(directWritable = true).install(launch, replaceForeign = false)

        val manual = assertInstanceOf(ManagedInstallResult.ManualRequired::class.java, result, result.toString())
        assertEquals(org, manual.file)
        assertEquals(text, Files.readString(org))
        assertFalse(Files.exists(org.resolveSibling("99-splice.json")))
        assertTrue("sudoedit '$org'" in manual.commands, manual.commands.toString())
    }

    @Test
    fun `a script that mentions a Splice variable is another program's and a laid launcher is not`() {
        val foreign = tmp.resolve("corp-wrapper")
        Files.writeString(foreign, "#!/bin/sh\n# Unsets CLAUDE_SPLICE_DESKTOP before it starts.\nexec \"\$@\"\n")
        val text = """{"processWrapper":"$foreign"}"""
        machine.write("managed-settings.json", text)
        val installer = machine.installer(directWritable = true)

        val kept = installer.install(launch, replaceForeign = false)
        assertInstanceOf(ManagedInstallResult.ManualRequired::class.java, kept, kept.toString())
        assertEquals(text, Files.readString(machine.managedFile))

        val moved = DesktopPrograms(tmp.resolve("old-state"), machine.env)
        UserHome.within(machine.home) { moved.lay() }
        machine.write("managed-settings.json", """{"processWrapper":"${moved.launch}"}""")
        val replaced = installer.install(launch, replaceForeign = false)
        assertInstanceOf(ManagedInstallResult.Installed::class.java, replaced, replaced.toString())
    }

    @Test
    fun `an install is not done where a drop-in read after Splice's own overrides it`() {
        val admin = machine.write("managed-settings.d/zz-admin.json", """{"parentSettingsBehavior":"first-wins"}""")

        val result = machine.installer(directWritable = false).install(launch)

        val manual = assertInstanceOf(ManagedInstallResult.ManualRequired::class.java, result, result.toString())
        assertEquals(admin, manual.file)
        assertTrue("sudoedit '$admin'" in manual.commands, manual.commands.toString())
        assertFalse(Files.exists(admin.resolveSibling("99-splice.json")))
    }

    @Test
    fun `an install is not done where sudo ends well and the settings stayed as they were`() {
        machine.write("managed-settings.json", """{"org":1}""")

        val result = machine.installer(directWritable = false, { PrivilegeExit(0, "") }).install(launch)

        assertInstanceOf(ManagedInstallResult.Failed::class.java, result, result.toString())
        assertFalse(Files.exists(receipt))
    }

    @Test
    fun `an interrupt while sudo runs waits for what it does and keeps the record to undo it`() {
        val started = tmp.resolve("started")
        val go = tmp.resolve("go")
        val held = "touch \"$1\"; while [ ! -e \"$2\" ]; do sleep 0.05; done; shift 2; exec \"$@\""
        val slowSudo = PrivilegeRunner { command ->
            val words = listOf("sh", "-c", held, "_", started.toString(), go.toString()) + command.drop(1)
            SudoRunner(TerminalOutput {})(words)
        }
        machine.write("managed-settings.json", """{"org":1}""")
        val result = AtomicReference<ManagedInstallResult>()
        val stillInterrupted = AtomicBoolean()
        val installing = thread {
            result.set(machine.installer(directWritable = false, slowSudo).install(launch))
            stillInterrupted.set(Thread.currentThread().isInterrupted)
        }
        while (installing.isAlive && !Files.exists(started)) Thread.onSpinWait()

        installing.interrupt()
        Files.createFile(go)
        installing.join()

        assertInstanceOf(ManagedInstallResult.Installed::class.java, result.get(), result.toString())
        assertTrue(stillInterrupted.get())
        val undone = machine.installer(directWritable = true).uninstall(launch)
        assertInstanceOf(ManagedUninstallResult.Uninstalled::class.java, undone, undone.toString())
        assertEquals(json("""{"org":1}"""), json(machine.managedFile))
    }

    @Test
    fun `the commands to run by hand name the file that overrides Splice's keys`() {
        machine.write("managed-settings.json", """{"processWrapper":"$launch","parentSettingsBehavior":"merge"}""")
        val org = machine.write("managed-settings.d/10-org.json", """{"parentSettingsBehavior":"first-wins"}""")

        val result = machine.installer(directWritable = false).install(launch, allowSudo = false)

        val manual = assertInstanceOf(ManagedInstallResult.ManualRequired::class.java, result, result.toString())
        assertTrue("sudoedit '$org'" in manual.commands, manual.commands.toString())
        assertFalse("sudoedit '${machine.managedFile}'" in manual.commands, manual.commands.toString())
    }

    @Test
    fun `the Windows commands remove the settings only once their backup is made`() {
        val folder = Files.createDirectories(tmp.resolve("O'Brien"))
        val file = folder.resolve("managed-settings.json")
        Files.writeString(file, """{"processWrapper":"$launch","parentSettingsBehavior":"merge"}""")

        val result = machine.installer(directWritable = false, folder = folder, osName = "Windows 11").uninstall(launch)

        val manual = assertInstanceOf(ManagedUninstallResult.ManualRequired::class.java, result, result.toString())
        val command = manual.commands.last()
        val quoted = "'" + file.toString().replace("'", "''") + "'"
        assertTrue(command.startsWith("Copy-Item -LiteralPath $quoted -Destination "), command)
        assertTrue(command.endsWith(" -ErrorAction Stop; if ($?) { Remove-Item -LiteralPath $quoted }"), command)
    }

    @Test
    fun `an install with nothing to do names the drop-in that holds the keys`() {
        val text = """{"processWrapper":"$launch","parentSettingsBehavior":"merge"}"""
        val dropIn = machine.write("managed-settings.d/99-splice.json", text)
        val out = mutableListOf<String>()
        val wrapper = DesktopWrapper(
            machine.env,
            TerminalOutput { out += it },
            TerminalOutput { out += it },
            osName = "Linux",
            managed = machine.settings(),
            installer = machine.installer(directWritable = true),
        )

        assertEquals(0, wrapper.run(listOf("--install")))

        assertEquals(listOf("splice: managed settings at $dropIn already hold both Splice keys."), out)
    }

    private fun json(file: Path): JsonObject = json(Files.readString(file))

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
