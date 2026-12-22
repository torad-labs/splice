package splice.setup.wizard

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdRehearsal
import splice.setup.TestHost
import splice.setup.capability.CapabilityAftercare
import splice.storage.install.seatdPipeRepository
import splice.terminal.ConfirmPrompt
import splice.terminal.WizardFrame
import java.nio.file.Files
import java.nio.file.Path

class SeatdInstallCommandTest(@param:TempDir private val home: Path) {
    private val share = home.resolve("share")
    private val state = home.resolve("state")
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "SPLICE_CONFIG" -> home.resolve("splice.toml").toString()
            "SPLICE_STATE_DIR" -> state.toString()
            "SPLICE_SHARE_DIR" -> share.toString()
            else -> null
        }
    }
    private val fixture = SeatdRehearsal(env)
    private val said = StringBuilder()

    @Test
    fun `one shell approval authorizes the existing install to refresh on upgrade`() {
        assertEquals(0, offer(answer = true))
        assertEquals(1, said.lines().count { "Install seatd?" in it })
        assertTrue(seatdPipeRepository in said && "open-source" in said, said.toString())
        assertTrue("opted_in" in Files.readString(state.resolve("seatd.json")))
        assertTrue(upgrade())
        assertTrue(Files.isExecutable(share.resolve("seatd/0.2.0/seatd-pipe")))
    }

    @Test
    fun `shell No records the decline and leaves an older binary alone after upgrading`() {
        assertEquals(0, offer(answer = true))
        assertEquals(1, offer(answer = false, version = "0.2.0"))
        assertTrue("declined" in Files.readString(state.resolve("seatd.json")))
        assertTrue(upgrade())
        assertFalse(Files.exists(share.resolve("seatd/0.2.0/seatd-pipe")))
    }

    @Test
    fun `a nonterminal shell shows the same information without making a decision`() {
        assertEquals(1, offer(answer = true, showOnly = true))
        assertEquals(1, offer(answer = null))
        assertTrue(seatdPipeRepository in said, said.toString())
        assertTrue("splice setup --update" in said, said.toString())
        assertFalse("Install seatd?" in said, said.toString())
        assertFalse(Files.exists(state.resolve("seatd.json")))
        assertFalse(Files.exists(share))
    }

    @Test
    fun `a rebuilt same-version seatd the person took is refreshed with no second question, once`() {
        assertEquals(0, offer(answer = true))
        val seatd = legacy()
        said.clear()

        assertEquals(0, offer(answer = false)) // a terminal: asking again would record this No
        assertFalse("Install seatd?" in said, said.toString())
        assertTrue("opted_in" in Files.readString(state.resolve("seatd.json")))
        assertEquals("seatd\n", Files.readString(seatd))
        said.clear()

        // The repeat must request no archive: the one fixture that would fail the checksum is the one asked.
        assertEquals(0, offer(answer = null, showOnly = true, installer = fixture.mismatched()))
        assertFalse("checksum" in said, said.toString())
        assertEquals("seatd\n", Files.readString(seatd))
    }

    @Test
    fun `a piped install refreshes a consented seatd of another version without asking`() {
        assertEquals(0, offer(answer = true))
        said.clear()

        assertEquals(0, offer(answer = null, version = "0.2.0", showOnly = true))
        assertFalse("Install seatd?" in said, said.toString())
        assertEquals("seatd\n", Files.readString(share.resolve("seatd/0.2.0/seatd")))
    }

    @Test
    fun `a failed refresh says so, exits nonzero and leaves the launchable seatd as it was`() {
        assertEquals(0, offer(answer = true))
        val seatd = legacy()
        said.clear()

        assertEquals(1, offer(answer = null, showOnly = true, installer = fixture.mismatched()))
        assertTrue("checksum" in said && "splice setup --update" in said, said.toString())
        assertEquals("legacy\n", Files.readString(seatd))
        assertTrue(Files.isExecutable(seatd))
    }

    @Test
    fun `a seatd the person never consented to is left as it is by a recut`() {
        val dir = Files.createDirectories(share.resolve("seatd/0.1.0"))
        val seatd = Files.writeString(dir.resolve("seatd"), "by hand\n")
        seatd.toFile().setExecutable(true)
        Files.createSymbolicLink(dir.resolve("seatd-pipe"), Path.of("seatd"))

        assertEquals(0, offer(answer = null, showOnly = true))
        assertEquals("by hand\n", Files.readString(seatd))
        assertFalse(Files.exists(state.resolve("seatd.json")))
    }

    @Test
    fun `a seatd the person installed themselves is theirs, so nothing is offered, installed or recorded`() {
        val bin = Files.createDirectories(home.resolve(".local/bin"))
        val theirs = Files.writeString(bin.resolve("seatd"), "their own\n")
        theirs.toFile().setExecutable(true)
        Files.createSymbolicLink(bin.resolve("seatd-pipe"), Path.of("seatd"))

        assertEquals(0, offer(answer = null))

        assertEquals("their own\n", Files.readString(theirs))
        assertFalse(Files.exists(share.resolve("seatd")), "splice laid a second seatd")
        assertFalse(Files.exists(state.resolve("seatd.json")))
        assertFalse("seatd" in said, said.toString())
    }

    @Test
    fun `required install verifies the pin and a second run does not fetch it again`() {
        assertEquals(
            0,
            SeatdInstallCommand(
                env,
                installer = fixture.installer(),
                prompts = SetupPrompts(TestHost.err),
            ).requireRuntime(),
        )
        assertTrue(fixture.installer().current())
        assertEquals(
            0,
            SeatdInstallCommand(
                env,
                installer = fixture.mismatched(),
                prompts = SetupPrompts(TestHost.err),
            ).requireRuntime(),
        )
    }

    @Test
    fun `required install refuses a bad archive and respects a prior refusal`() {
        assertEquals(
            1,
            SeatdInstallCommand(
                env,
                installer = fixture.mismatched(),
                prompts = SetupPrompts(TestHost.err),
            ).requireRuntime(),
        )
        assertFalse(fixture.installer().ready())
        assertEquals(1, offer(answer = false))
        assertEquals(
            1,
            SeatdInstallCommand(
                env,
                installer = fixture.installer(),
                prompts = SetupPrompts(TestHost.err),
            ).requireRuntime(),
        )
        assertFalse(fixture.installer().ready())
    }

    private fun offer(
        answer: Boolean?,
        version: String = "0.1.0",
        showOnly: Boolean = false,
        installer: SeatdCompanion = fixture.installer(version),
    ): Int {
        val prompts = SetupPrompts(
            TestHost.err,
            frame = WizardFrame(
                out = said,
                ask = ConfirmPrompt { question, default ->
                    said.appendLine(question)
                    assertFalse(default)
                    checkNotNull(answer)
                },
            ),
            hasConsole = { answer != null },
        )
        return SeatdInstallCommand(env, prompts, installer).run(showOnly)
    }

    /** What an install from before this release's receipts looks like: launchable, but no archive vouches for it. */
    private fun legacy(): Path {
        val dir = share.resolve("seatd/0.1.0")
        Files.list(dir).use { it.filter { file -> file.fileName.toString().startsWith(".archive-") }.toList() }
            .forEach(Files::delete)
        return Files.writeString(dir.resolve("seatd"), "legacy\n")
    }

    private fun upgrade(): Boolean =
        CapabilityAftercare(env, hub = { emptyList() }, seatd = fixture.installer("0.2.0"))
            .aftercare(TerminalOutput { said.appendLine(it) }).run(auto = true)
}
