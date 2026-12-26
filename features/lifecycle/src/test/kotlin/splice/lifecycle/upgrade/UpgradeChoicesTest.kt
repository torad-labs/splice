// These are the three decisions a script or a person can make before activation, and the health report afterwards.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class UpgradeChoicesTest : UpgradeRig() {
    private val future = "[daemon]\ncontrol_port = 1\nfuture = [\n  2,\n]\n"
    private val rollback = listOf("--rollback", "--now")

    private fun upgraded(home: Path): UpgradeCommand {
        flatInstall(home)
        val cmd = command(home, release(home))
        val (ok, text) = captured { cmd.upgrade(listOf("--now")) }
        assertTrue(ok, text)
        Files.writeString(config(home), future)
        configCheck = UpgradeExit(3, "  - daemon.future (line 3): unknown setting")
        draftCheck = { draft ->
            assertEquals(config(home).parent, draft.parent)
            val changed = Files.readString(draft)
            assertTrue(changed.lines().drop(2).take(3).all { it.startsWith("# set aside for $INSTALLED: ") })
            assertEquals(future, changed.replace("# set aside for $INSTALLED: ", ""))
            UpgradeExit(0, "")
        }
        return cmd
    }

    private fun config(home: Path): Path = home.resolve(".config/splice/splice.toml")

    @Test
    fun `the older jar accepts the trial but only the named answer lets rollback edit the file`(@TempDir home: Path) {
        val cmd = upgraded(home)
        val (code, said) = exit { cmd.upgrade(rollback) }
        assertEquals(4, code, said)
        assertTrue("daemon.future" in said && "--set-aside" in said, said)
        assertEquals("9.9.9", link(home, "current"))
        assertEquals(future, Files.readString(config(home)))
        val (back, lines) = exit { cmd.upgrade(rollback + "--set-aside") }
        assertEquals(0, back, lines)
        val copy = Files.walk(home).use { files ->
            files.filter { "splice.toml.bak-" in it.toString() }.toList().single()
        }
        assertEquals(future, Files.readString(copy))
        assertTrue(copy.toString() in lines, lines)
        assertTrue("# set aside for $INSTALLED: future" in Files.readString(config(home)))
        assertEquals(INSTALLED, link(home, "current"))
    }

    @Test
    fun `a terminal defaults to leaving lines alone and accepts an explicit yes`(@TempDir home: Path) {
        var agree = false
        confirm = UpgradeConfirm { _, default -> agree || default }
        val cmd = upgraded(home)
        assertEquals(1, cmd.upgrade(rollback))
        assertEquals(future, Files.readString(config(home)))
        agree = true
        assertEquals(0, cmd.upgrade(rollback))
        assertEquals(INSTALLED, link(home, "current"))
    }

    @Test
    fun `a failed rollback undoes the comments but never overwrites a later edit`(@TempDir home: Path) {
        val cmd = upgraded(home)
        offlineVersion = INSTALLED
        val args = rollback + "--set-aside"
        assertEquals(1, cmd.upgrade(args))
        assertEquals(future, Files.readString(config(home)))
        val edited = "# later edit\n"
        servingVersion = { at ->
            link(at, "current").also {
                if (it == INSTALLED && Files.readString(config(home)) != edited) Files.writeString(config(home), edited)
            }
        }
        val (code, said) = exit { cmd.upgrade(args) }
        assertEquals(1, code, said)
        assertTrue("changed after the switch" in said, said)
        assertEquals(edited, Files.readString(config(home)))
    }

    @Test
    fun `a listener goes off as a whole but a provider only loses a single setting`() {
        val text = """
            [providers."work"]
            dialect = "openai-chat"
            future = 4
            [server]
            enabled = true
            future_limit = 2
        """.trimIndent()
        val settings = TrialSettings(text, "0.7.3")
        val one = checkNotNull(settings.next("  - providers.work.future (line 3): not known"))
        assertTrue(one.startsWith("[providers.\"work\"]\ndialect = \"openai-chat\"\n# set aside"))
        assertTrue("\n[server]\nenabled = true" in one)
        val both = checkNotNull(settings.next("  - server.future_limit (line 6): not known"))
        assertTrue(both.lines().drop(2).all { it.startsWith("# set aside for 0.7.3: ") })
        assertEquals(null, TrialSettings(text, "0.7.3").next("  - providers.work (line 1): missing key"))
    }

    @Test
    fun `the rollback's fix session can fix a finding with no line`(@TempDir home: Path) {
        atTerminal = true
        val cmd = upgraded(home)
        configCheck = UpgradeExit(3, "  - splice.toml: syntax error")
        fixLeaves = UpgradeExit(0, "")
        assertEquals(0, cmd.upgrade(rollback))
        assertEquals(INSTALLED, link(home, "current"))
    }

    @Test
    fun `only unchecked permits a switch without a verdict, never a version that does not serve`(@TempDir home: Path) {
        val cmd = upgraded(home)
        configCheck = UpgradeExit(2, "no verdict")
        val (code, said) = exit { cmd.upgrade(rollback) }
        assertEquals(4, code, said)
        assertTrue("--unchecked" in said, said)
        assertEquals("9.9.9", link(home, "current"))
        offlineVersion = INSTALLED
        assertEquals(1, cmd.upgrade(rollback + "--unchecked"))
        assertEquals("9.9.9", link(home, "current"))
        offlineVersion = null
        assertEquals(0, cmd.upgrade(rollback + "--unchecked"))
    }

    @Test
    fun `retired variable advice does not hide a newly broken provider or a hard finding`(@TempDir home: Path) {
        flatInstall(home)
        val cmd = command(home, release(home))
        val mixed = """
            splice: warning: SPLICE_OLD: retired variable
            splice: splice boots past these; `splice check-config --fix` offers each one's fix
            splice: off: providers.work (line 8): certificate missing
        """.trimIndent()
        configCheck = UpgradeExit(3, mixed)
        val (code, said) = exit { cmd.upgrade(emptyList()) }
        assertEquals(4, code, said)
        assertTrue("--leave-out-broken" in said && "providers.work" in said, said)
        configCheck = UpgradeExit(3, "$mixed\n  - splice.toml: syntax error")
        assertEquals(1, cmd.upgrade(listOf("--leave-out-broken")))
        assertEquals("old-jar", read(home, "splice.jar"))
    }

    @Test
    fun `upgrade checks for a newly broken provider after waiting`(@TempDir home: Path) {
        flatInstall(home)
        val cmd = command(home, release(home))
        breakProviderDuringWait(home)
        val (code, said) = exit { cmd.upgrade(listOf("--wait")) }
        assertEquals(4, code, said)
        assertTrue("--leave-out-broken" in said && "providers.work" in said, said)
        assertEquals("old-jar", read(home, "splice.jar"))
    }

    @Test
    fun `rollback checks for a newly broken provider after waiting`(@TempDir home: Path) {
        val cmd = upgraded(home)
        configCheck = UpgradeExit(0, "")
        breakProviderDuringWait(home)
        val (code, said) = exit { cmd.upgrade(listOf("--rollback", "--wait")) }
        assertEquals(4, code, said)
        assertTrue("--leave-out-broken" in said && "providers.work" in said, said)
        assertEquals("9.9.9", link(home, "current"))
        assertEquals(INSTALLED, link(home, "previous"))
    }

    private fun breakProviderDuringWait(home: Path) {
        duringWait = {
            Files.writeString(config(home), "[providers.work]\n")
            configCheck = UpgradeExit(3, "splice: off: providers.work (line 1): certificate missing")
        }
    }

    @Test
    fun `only a working part going off requires consent`(@TempDir home: Path) {
        flatInstall(home)
        val cmd = command(home, release(home))
        configCheck = UpgradeExit(3, "splice: off: providers.work (line 8): certificate missing")
        val (code, said) = exit { cmd.upgrade(emptyList()) }
        assertEquals(4, code, said)
        assertTrue("--leave-out-broken" in said && "providers.work" in said, said)
        assertEquals("old-jar", read(home, "splice.jar"))
        assertEquals(0, cmd.upgrade(listOf("--leave-out-broken")))
        configCheck = UpgradeExit(3, "splice: off: daemon.unknown (line 8): unused setting: retired")
        assertEquals(0, cmd.upgrade(rollback))
    }

    @Test
    fun `a new red row with no terminal keeps the version and names the way back`(@TempDir home: Path) {
        flatInstall(home)
        afterRed = true
        val (ok, text) = captured { command(home, release(home)).upgrade(emptyList()) }
        assertTrue(ok, text)
        assertTrue("installation/PATH" in text && "splice upgrade --rollback" in text)
        assertFalse("Keep 9.9.9?" in text)
    }

    @Test
    fun `at a terminal a newly red row asks, Enter keeps the release and no restores it`(@TempDir home: Path) {
        for (keep in listOf(true, false)) {
            val tmp = home.resolve(keep.toString())
            flatInstall(tmp)
            afterRed = true
            confirm = UpgradeConfirm { question, default ->
                assertTrue("Keep 9.9.9" in question)
                keep && default
            }
            val (ok, said) = captured { command(tmp, release(tmp)).upgrade(emptyList()) }
            assertEquals(keep, ok, said)
            assertEquals(if (keep) "9.9.9" else INSTALLED, link(tmp, "current"))
        }
    }

    @Test
    fun `a missing report does not undo a serving release`(@TempDir home: Path) {
        flatInstall(home)
        noReport = true
        val (ok, said) = captured { command(home, release(home)).upgrade(emptyList()) }
        assertTrue(ok, said)
        assertTrue("could not be compared" in said, said)
    }

    @Test
    fun `a head that was not ready does not undo the upgrade, one that was ready does`(@TempDir home: Path) {
        for (ready in listOf(true, false)) {
            val tmp = home.resolve(ready.toString())
            flatInstall(tmp)
            beforeReady = ready
            afterReady = false
            verbRestarts = 0
            val (ok, said) = captured { command(tmp, release(tmp)).upgrade(emptyList()) }
            assertEquals(!ready, ok, said)
            assertEquals(if (ready) INSTALLED else "9.9.9", link(tmp, "current"))
        }
    }
}
