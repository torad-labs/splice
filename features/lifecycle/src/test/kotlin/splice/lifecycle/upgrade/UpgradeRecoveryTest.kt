// What an upgrade leaves on disk when it stops part way, or finds files it did not write: the release comes over HTTP
// from a loopback site, and what is read is the install's own folders.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

internal class UpgradeRecoveryTest : UpgradeRig() {

    /** Runs `splice upgrade --to v9.9.9` with [flags] against a release served over HTTP. */
    private fun upgrade(home: Path, vararg flags: String): Pair<Boolean, String> {
        release(home)
        return LocalReleaseSite(files = home.resolve("release")).use { site ->
            captured { command(home, site.url).upgrade(listOf("--to", "v9.9.9", *flags)) }
        }
    }

    private fun releases(home: Path): Path = Files.createDirectories(home.resolve("share/releases"))

    /** RED before: only a refusal put the folder back, so `previous` was left naming a build nothing had confirmed. */
    @Test
    fun `an upgrade interrupted while it waits leaves previous naming the build it named`(@TempDir home: Path) {
        flatInstall(home)
        val slot = Files.createDirectories(releases(home).resolve("9.9.9"))
        Files.writeString(slot.resolve("splice.jar"), "previous-jar")
        Files.createSymbolicLink(releases(home).resolve("previous"), Path.of("9.9.9"))
        duringWait = { throw InterruptedException("stopped") }

        assertThrows(InterruptedException::class.java) { upgrade(home, "--wait") }

        assertEquals("previous-jar", Files.readString(slot.resolve("splice.jar")))
        assertEquals(setOf(INSTALLED, "9.9.9"), releaseDirs(home))
    }

    /** RED before: every folder under releases that no pointer named was deleted, whoever had put it there. */
    @Test
    fun `an upgrade prunes old releases and leaves a folder that is not one`(@TempDir home: Path) {
        flatInstall(home)
        Files.createDirectories(releases(home).resolve("0.0.1"))
        val own = Files.createDirectories(releases(home).resolve("manual-backup"))
        Files.writeString(own.resolve("notes.txt"), "mine")

        val (ok, out) = upgrade(home)

        assertTrue(ok, out)
        assertEquals(setOf(INSTALLED, "9.9.9", "manual-backup"), releaseDirs(home))
        assertEquals("mine", Files.readString(own.resolve("notes.txt")))
    }

    /** RED before: the stage was named by pid alone, so a dead upgrade's stage under a reused pid was staged into, and
     *  the hub programs it held went live though this release published none. */
    @Test
    fun `a stage an earlier upgrade abandoned under this pid contributes nothing`(@TempDir home: Path) {
        flatInstall(home)
        val stale = Files.createDirectories(releases(home).resolve(".staging-${ProcessHandle.current().pid()}"))
        listOf(HUB_HOLDER, HUB_FRONT).forEach { Files.writeString(stale.resolve(it), "unverified") }

        val (ok, out) = upgrade(home)

        assertTrue(ok, out)
        assertFalse(Files.exists(home.resolve("share/$HUB_HOLDER")), "an unverified hub program went live")
        assertFalse(Files.exists(home.resolve("share/$HUB_FRONT")), "an unverified hub program went live")
    }

    /** RED before: printing the edit's diff decoded it as UTF-8 after the launcher was replaced, and that failure
     *  refused the upgrade without putting the launcher back. */
    @Test
    fun `an edited launcher that is not UTF-8 is kept and does not stop the upgrade`(@TempDir home: Path) {
        flatInstall(home)
        pristine(home)
        val edited = "#!/bin/sh\n# ".toByteArray() + byteArrayOf(-1, -2) + "\n".toByteArray()
        Files.write(home.resolve("share/splice-launch"), edited)

        val (ok, out) = upgrade(home)

        assertTrue(ok, out)
        assertEquals(NEWER, read(home, "splice-launch"))
        assertArrayEquals(edited, Files.readAllBytes(releases(home).resolve("$INSTALLED/splice-launch.edited")))
    }

    /** RED before: a stage of a whole release stayed on disk when the live jar could not be recorded. */
    @Test
    fun `an install whose live jar is gone leaves no stage behind`(@TempDir home: Path) {
        flatInstall(home)
        Files.delete(home.resolve("share/splice.jar"))

        assertThrows(NoSuchFileException::class.java) { upgrade(home) }

        assertEquals(0L, stagingDirs(home))
    }

    /** RED before: a pointer that could not be replaced left its temporary link beside it. */
    @Test
    fun `a pointer that cannot be replaced leaves no temporary link`(@TempDir home: Path) {
        flatInstall(home)
        Files.createDirectories(releases(home).resolve("previous/in-the-way"))

        val (ok, out) = upgrade(home)

        assertFalse(ok, out)
        val left = Files.list(releases(home)).use { all -> all.map { it.fileName.toString() }.toList() }
        assertEquals(emptyList<String>(), left.filter { it.endsWith(".tmp") })
    }

    /** RED before: "nothing activated" was printed over an install that was left on the release that failed. */
    @Test
    fun `an upgrade that cannot put the old release back says which one is installed`(@TempDir home: Path) {
        flatInstall(home)
        afterReady = false
        servingVersion = {
            Files.deleteIfExists(releases(home).resolve("$INSTALLED/splice-launch"))
            link(home, "current")
        }

        val (ok, out) = upgrade(home)

        assertFalse(ok, out)
        assertEquals("9.9.9", link(home, "current"))
        assertFalse(out.contains("nothing activated"), out)
        assertTrue(out.contains("9.9.9 is what is installed now"), out)
        assertTrue(out.contains("putting $INSTALLED back failed"), out)
    }
}
