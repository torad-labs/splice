// `splice upgrade` when the answer is "nothing to do" or "nothing to undo": the release already installed, the
// previous release kept through the prune, and a doctor that goes red after the restart.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class UpgradeSteadyStateTest : UpgradeRig() {

    @Test
    fun `upgrading to the release already installed changes nothing and restarts nothing`(@TempDir home: Path) {
        val intact = flatInstall(home)
        reportedVersion = INSTALLED

        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v$INSTALLED")) }

        assertTrue(ok, out)
        assertTrue(out.contains("$INSTALLED is already installed"), out)
        assertEquals("old-jar", read(home, "splice.jar"), "the live jar is untouched")
        assertEquals(0, unitRestarts + verbRestarts, "no restart for an upgrade that changed nothing")
        assertEquals(0, stagingDirs(home), "the staged copy was discarded")
        assertIntact(intact)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the previous release survives the prune and debris does, until the next upgrade replaces it`(
        @TempDir home: Path,
    ) {
        flatInstall(home)
        Files.createDirectories(home.resolve("share/releases/1.0.0"))
        val base = release(home)

        assertTrue(captured { command(home, base).upgrade(listOf("--to", "v9.9.9", "--now")) }.first)
        assertEquals(setOf(INSTALLED, "9.9.9"), releaseDirs(home), "previous kept, old debris pruned")
        assertEquals(INSTALLED, link(home, "previous"))

        reportedVersion = "9.9.10"
        assertTrue(captured { command(home, base).upgrade(listOf("--to", "v9.9.10", "--now")) }.first)
        assertEquals(setOf("9.9.9", "9.9.10"), releaseDirs(home), "the next upgrade made 9.9.9 the previous")
        assertEquals("9.9.9", link(home, "previous"))
    }

    @Test
    fun `a version that never answers is put back and refused`(@TempDir home: Path) {
        flatInstall(home)
        offlineVersion = reportedVersion
        val base = release(home)

        val (ok, out) = captured { command(home, base).upgrade(listOf("--to", "v9.9.9", "--now")) }

        assertFalse(ok, out)
        assertEquals("old-jar", read(home, "splice.jar"), "the release it replaced is live again")
        assertEquals(INSTALLED, link(home, "current"))
        assertTrue(UpgradeLayout(env(home, base)).rejected.has("9.9.9"), "auto-update must not install it again: $out")
    }
}
