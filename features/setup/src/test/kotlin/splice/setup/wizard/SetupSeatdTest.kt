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
import splice.terminal.WizardFrame
import java.nio.file.Files
import java.nio.file.Path

class SetupSeatdTest(@param:TempDir private val home: Path) {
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
        assertEquals(0, offer(answer = null, version = "0.2.0", option = "no"))
        assertTrue("declined" in Files.readString(state.resolve("seatd.json")))
        assertTrue(upgrade())
        assertFalse(Files.exists(share.resolve("seatd/0.2.0/seatd-pipe")))
    }

    @Test
    fun `the installer downloads by default and an explicit answer overrides a remembered decline`() {
        assertEquals(0, offer(answer = null, option = "no"))
        assertFalse(fixture.installer().ready())
        assertEquals(0, offer(answer = null))
        assertTrue("you said no earlier" in said, said.toString())
        assertFalse(fixture.installer().ready())
        assertEquals(0, offer(answer = null, option = "yes"))
        assertTrue(fixture.installer().current())
        assertTrue("opted_in" in Files.readString(state.resolve("seatd.json")))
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
        assertEquals(0, offer(answer = null, installer = fixture.mismatched()))
        assertFalse("checksum" in said, said.toString())
        assertEquals("seatd\n", Files.readString(seatd))
    }

    @Test
    fun `a piped install refreshes a consented seatd of another version without asking`() {
        assertEquals(0, offer(answer = true))
        said.clear()

        assertEquals(0, offer(answer = null, version = "0.2.0"))
        assertFalse("Install seatd?" in said, said.toString())
        assertEquals("seatd\n", Files.readString(share.resolve("seatd/0.2.0/seatd")))
    }

    @Test
    fun `a failed refresh says so, goes on and leaves the launchable seatd as it was`() {
        assertEquals(0, offer(answer = true))
        val seatd = legacy()
        said.clear()

        assertEquals(0, offer(answer = null, installer = fixture.mismatched()))
        assertTrue("checksum" in said && "splice setup --update" in said, said.toString())
        assertEquals("legacy\n", Files.readString(seatd))
        assertTrue(Files.isExecutable(seatd))
    }

    @Test
    fun `an old managed copy without a recorded choice is not a refusal`() {
        val dir = Files.createDirectories(share.resolve("seatd/0.1.0"))
        val seatd = Files.writeString(dir.resolve("seatd"), "by hand\n")
        seatd.toFile().setExecutable(true)
        Files.createSymbolicLink(dir.resolve("seatd-pipe"), Path.of("seatd"))

        assertEquals(0, offer(answer = null))
        assertEquals("seatd\n", Files.readString(seatd))
        assertTrue("opted_in" in Files.readString(state.resolve("seatd.json")))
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
    fun `a script gets the choice and the option when a first download fails`() {
        assertEquals(4, offer(answer = null, installer = fixture.mismatched()))
        assertTrue("SPLICE_SEATD=no" in said, said.toString())
        assertFalse(Files.exists(state.resolve("seatd.json")))
        assertEquals(0, offer(answer = null, installer = fixture.mismatched(), option = "no"))
        assertFalse(fixture.installer().ready())
    }

    @Test
    fun `a wrong option and Stop both leave the choice open`() {
        assertEquals(1, offer(answer = null, option = "maybe"))
        assertTrue("must be yes or no" in said)
        assertEquals(1, offer(answer = true, installer = fixture.mismatched()))
        assertFalse(Files.exists(state.resolve("seatd.json")))
        assertFalse(fixture.installer().ready())
    }

    @Test
    fun `a person can go on without seatd after a failed download`() {
        assertEquals(0, offer(answer = false, installer = fixture.mismatched(), option = "yes"))
        assertTrue("checksum" in said)
        assertTrue("declined" in Files.readString(state.resolve("seatd.json")))
        assertFalse(fixture.installer().ready())
    }

    @Test
    fun `a missing archive can be retried and explicit yes still requires the download`() {
        assertEquals(0, offer(answer = null, installer = fixture.missingAsset()))
        assertTrue("download is still pending" in said && "splice setup --update" in said)
        assertFalse(Files.exists(state.resolve("seatd.json")))
        assertEquals(4, offer(answer = null, installer = fixture.missingAsset(), option = "yes"))
        assertEquals(0, offer(answer = null, option = "no"))
        assertEquals(0, offer(answer = null, option = "yes", aftercare = true))
        assertTrue(fixture.installer().ready())
    }

    private fun offer(
        answer: Boolean?,
        version: String = "0.1.0",
        installer: SeatdCompanion = fixture.installer(version),
        option: String? = null,
        aftercare: Boolean = false,
    ): Int {
        val answers = if (answer == true) ArrayDeque(listOf("1", "3")) else ArrayDeque(listOf("2"))
        val prompts = SetupPrompts(
            TestHost.err,
            frame = WizardFrame(out = said),
            hasConsole = { answer != null },
            readLine = { answers.removeFirst() },
        )
        val reader = EnvReader { if (it == "SPLICE_SEATD") option else env(it) }
        val step = prompts.seatd(reader, installer)
        val mode = when {
            aftercare -> SeatdStep.AFTERCARE
            answer == null -> SeatdStep.INSTALLER
            else -> SeatdStep.SETUP
        }
        return if (step.apply(step.answer(mode))) 0 else step.failureExit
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
