// What a person's commands run after splice linked, replaced or removed them: each is started as a program from the
// bin folder, so a name that is gone, or that runs the wrong thing, fails here whatever the verb answered.
package splice.launch.install

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

class LinkedCommandsRunTest {
    @TempDir
    lateinit var home: Path

    private val env = EnvReader { null }
    private val said = mutableListOf<String>()
    private val output = TerminalOutput { said += it }
    private val bin: Path get() = Files.createDirectories(home.resolve(".local/bin"))
    private val shim: Path get() = Files.createDirectories(home.resolve(".local/share/splice")).resolve("splice-launch")

    private fun program(path: Path, says: String): Path {
        Files.writeString(path, "#!/bin/sh\necho '$says'\n")
        assertTrue(path.toFile().setExecutable(true))
        return path
    }

    private fun running(command: String): String {
        val child = ProcessBuilder(bin.resolve(command).toString()).redirectErrorStream(true).start()
        return child.inputStream.bufferedReader().readText().trim().also { child.waitFor() }
    }

    private fun door(command: String) {
        val config = Files.createDirectories(home.resolve(".config/splice")).resolve("splice.toml")
        Files.writeString(
            config,
            """
            [daemon]
            control_port = 3096

            [providers.codex]
            dialect = "openai-responses"
            base_url = "https://x"
            auth = { kind = "chatgpt-oauth" }

            [heads.claudex]
            provider = "codex"
            port = 3099
            discovery_prefix = "claude-codex--"
            pinned_model = "gpt-5.6-sol"

            [door.commands.$command]
            provider = "codex"
            """.trimIndent(),
        )
    }

    @Test
    fun `a command runs as before when splice's link could not take its name`() = UserHome.within<Unit>(home) {
        program(shim, "splice")
        program(bin.resolve("splice"), "mine")
        val linker = InstallLinker(output, claim = { _, _ -> throw IOException("no free inode") })

        val result = linker.link("splice", env, replace = true)

        assertTrue(result is CommandLink.Failed, "$result")
        assertEquals("mine", running("splice"), "$said")
        assertEquals(listOf("splice"), Files.list(bin).use { all -> all.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `a program that took the name first runs, and the old command is kept`() = UserHome.within<Unit>(home) {
        program(shim, "splice")
        program(bin.resolve("splice"), "mine")
        val linker = InstallLinker(output, claim = { link, target ->
            program(link, "newcomer")
            ExclusiveSymlinkClaim(link, target)
        })

        val result = linker.link("splice", env, replace = true) as CommandLink.Failed

        assertEquals("newcomer", running("splice"))
        val kept = Files.newDirectoryStream(bin, "splice.before-splice-*").use { it.single() }
        assertEquals("mine", running(kept.fileName.toString()))
        assertTrue(kept.toString() in result.reason, result.reason)
    }

    @Test
    fun `a launch shim that cannot run never takes a working command's place`() = UserHome.within<Unit>(home) {
        door("team")
        program(bin.resolve("splice"), "mine")
        Files.createDirectories(shim)

        val folder = InstallCommand(output, output).install(null, env, replace = setOf("splice"))
        assertTrue(folder is InstallResult.Refused, "$folder")
        assertEquals("mine", running("splice"))

        Files.delete(shim)
        Files.writeString(shim, "#!/bin/sh\necho splice\n")
        val plain = InstallCommand(output, output).install(null, env, replace = setOf("splice"))
        assertTrue(plain is InstallResult.Refused, "$plain")
        assertEquals("mine", running("splice"))
    }

    @Test
    fun `a command on the door goes when it is uninstalled by name`() = UserHome.within<Unit>(home) {
        program(shim, "splice")
        door("team")
        val command = InstallCommand(output, output)
        assertTrue(command.install("team", env) is InstallResult.Linked)
        assertEquals("splice", running("team"))

        assertTrue(command.uninstall("team", env), "$said")

        assertFalse(Files.exists(bin.resolve("team"), NOFOLLOW_LINKS), "$said")
        assertEquals("splice", running("splice"))
    }

    @Test
    fun `a program that takes a removed head's command name still runs`() = UserHome.within<Unit>(home) {
        program(shim, "splice")
        Files.createSymbolicLink(bin.resolve("claudex"), shim)
        val links = WrapperLinks({ bin }, LogSink { said += it }) { _, link ->
            Files.delete(link)
            program(link, "mine")
        }

        links.unlink("claudex")

        assertEquals("mine", running("claudex"), "$said")
    }
}
