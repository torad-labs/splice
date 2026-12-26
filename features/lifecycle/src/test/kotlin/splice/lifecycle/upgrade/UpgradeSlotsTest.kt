// What an upgrade does to the release folders that `current` and `previous` name. A pointer must keep naming the build
// it named until an activation replaces it, and the old previous stays on disk until the new release is confirmed:
// before, the upgrade deleted the folder it was about to replace, and pruned every other old release before the
// restarted daemon had answered, so a release that failed its checks left nothing to go back past.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

internal class UpgradeSlotsTest : UpgradeRig() {

    /** A install.sh-shaped install: the running build is `current`, and `previous` names [previous] with [content] in it. */
    private fun install(home: Path, previous: String, content: String) {
        flatInstall(home)
        val releases = Files.createDirectories(home.resolve("share/releases"))
        slot(releases.resolve(INSTALLED), "old-jar", STOCK)
        slot(releases.resolve(previous), content, "previous launcher")
        Files.createSymbolicLink(releases.resolve("current"), Path.of(INSTALLED))
        Files.createSymbolicLink(releases.resolve("previous"), Path.of(previous))
    }

    private fun slot(dir: Path, jar: String, launcher: String) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("splice.jar"), jar)
        Files.writeString(dir.resolve("splice-launch"), launcher)
    }

    private fun aside(home: Path): List<String> = Files.list(home.resolve("share/releases")).use { entries ->
        entries.map { it.fileName.toString() }.filter { it.startsWith(".displaced") }.toList()
    }

    @Test
    fun `an upgrade the wait declines leaves previous naming the build it named`(@TempDir home: Path) {
        install(home, previous = "9.9.9", content = "previous-jar")
        inflightAfter = InflightRead.Count(2)
        maxWaitMs = 50

        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9", "--wait")) }

        assertFalse(ok, out)
        assertEquals("9.9.9", link(home, "previous"))
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals("previous-jar", Files.readString(home.resolve("share/releases/9.9.9/splice.jar")))
        assertEquals(emptyList<String>(), aside(home))
    }

    @Test
    fun `an upgrade that activates replaces the folder previous named and keeps no copy of it`(@TempDir home: Path) {
        install(home, previous = "9.9.9", content = "previous-jar")

        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9", "--now")) }

        assertTrue(ok, out)
        assertEquals("9.9.9", link(home, "current"))
        assertEquals(INSTALLED, link(home, "previous"))
        assertEquals("new-jar", Files.readString(home.resolve("share/releases/9.9.9/splice.jar")))
        assertEquals(emptyList<String>(), aside(home))
    }

    @Test
    fun `a release put back after its checks failed restores the older previous pointer and leaves it on disk`(
        @TempDir home: Path,
    ) {
        install(home, previous = "1.0.0", content = "ancient-jar")
        offlineVersion = reportedVersion

        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9", "--now")) }

        assertFalse(ok, out)
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals("1.0.0", link(home, "previous"))
        assertEquals("ancient-jar", Files.readString(home.resolve("share/releases/1.0.0/splice.jar")))
        assertTrue("1.0.0" in releaseDirs(home), "the build before the failed one is not pruned: ${releaseDirs(home)}")
    }

    @Test
    fun `a failed upgrade reusing the previous slot name restores previous and its original bytes`(
        @TempDir home: Path,
    ) {
        install(home, previous = "9.9.9", content = "previous-jar")
        offlineVersion = reportedVersion

        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9", "--now")) }

        assertFalse(ok, out)
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals("9.9.9", link(home, "previous"))
        assertEquals("previous-jar", Files.readString(home.resolve("share/releases/9.9.9/splice.jar")))
        assertEquals("old-jar", read(home, "splice.jar"))
        assertEquals(emptyList<String>(), aside(home))
    }

    @Test
    fun `an explicit rollback that does not serve undoes the flip and does not refuse the running release`(
        @TempDir home: Path,
    ) {
        install(home, previous = "1.0.0", content = "ancient-jar")
        offlineVersion = reportedVersion
        val base = release(home)

        val (ok, out) = captured { command(home, base).upgrade(listOf("--rollback", "--now")) }

        assertFalse(ok, out)
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals("1.0.0", link(home, "previous"))
        assertEquals("old-jar", read(home, "splice.jar"))
        assertEquals(STOCK, read(home, "splice-launch"))
        assertFalse(UpgradeLayout(env(home, base)).rejected.has(INSTALLED), out)
    }

    @Test
    fun `an explicit rollback that serves stays despite an old red row`(@TempDir home: Path) {
        install(home, previous = "9.9.9", content = "previous-jar")
        beforeRed = true
        afterRed = true
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--rollback", "--now")) }
        assertTrue(ok, out)
        assertEquals("9.9.9", link(home, "current"))
        assertTrue("Already red" in out, out)
    }

    private fun layout(home: Path) = UpgradeLayout(
        EnvReader { name -> if (name == "SPLICE_SHARE_DIR") home.resolve("share").toString() else null },
    )

    /** [setAside] has moved the folder [name] out of the way and a replacement stands in its place. */
    private fun replaced(layout: UpgradeLayout, name: String, pointed: Boolean): Pair<Path, Path?> {
        Files.createDirectories(layout.releases)
        val dir = layout.releases.resolve(name)
        slot(dir, "old", "old launcher")
        if (pointed) layout.point(layout.previous, Path.of(name))
        val aside = layout.setAside(dir)
        slot(dir, "new", "new launcher")
        return dir to aside
    }

    @Test
    fun `a replaced folder a pointer names comes back when the replacement is not activated`(@TempDir home: Path) {
        val layout = layout(home)
        val (dir, aside) = replaced(layout, "2.0.0", pointed = true)

        layout.settleAside(dir, aside, activated = false)

        assertEquals("old", Files.readString(dir.resolve("splice.jar")))
        assertFalse(Files.exists(aside!!), "the replacement was removed with it, nothing is left aside")
    }

    @Test
    fun `a replaced folder keeps its replacement once that is activated`(@TempDir home: Path) {
        val layout = layout(home)
        val (dir, aside) = replaced(layout, "2.0.0", pointed = true)

        layout.settleAside(dir, aside, activated = true)

        assertEquals("new", Files.readString(dir.resolve("splice.jar")))
        assertFalse(Files.exists(aside!!))
    }

    @Test
    fun `a replaced folder no pointer names is not brought back`(@TempDir home: Path) {
        val layout = layout(home)
        val (dir, aside) = replaced(layout, "2.0.0", pointed = false)

        layout.settleAside(dir, aside, activated = false)

        assertEquals("new", Files.readString(dir.resolve("splice.jar")), "the candidate stays staged")
        assertFalse(Files.exists(aside!!))
    }

    @Test
    fun `a folder set aside by an upgrade that died is debris the next upgrade prunes`(@TempDir home: Path) {
        val layout = layout(home)
        val (_, aside) = replaced(layout, "2.0.0", pointed = true)

        assertTrue(aside in layout.prunable())
    }
}
