// Upgrade preflight, staging cleanup, wrapper failure rollback, fetch refusal and install lock tests.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

internal class UpgradePreflightTest : UpgradeRig() {

    @Test
    fun `a release whose jar reports another version than --to is refused and leaves no staging`(
        @TempDir home: Path,
    ) {
        flatInstall(home)
        reportedVersion = "9.9.8"
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9")) }
        assertFalse(ok, out)
        assertTrue(out.contains("reporting 9.9.8"), out)
        assertFalse(Files.exists(home.resolve("share/releases/9.9.9")))
        assertFalse(Files.exists(home.resolve("share/releases/9.9.8")))
        assertEquals(0, stagingDirs(home))
        assertEquals("old-jar", read(home, "splice.jar"))
    }

    @Test
    fun `a verification failure after the jar was fetched leaves no staging either`(@TempDir home: Path) {
        flatInstall(home)
        val shimOnly = mapOf("splice.jar" to "new-jar".toByteArray(), "splice-launch" to "x".toByteArray())
        val (ok, out) = captured { command(home, release(home, sums = shimOnly)).upgrade(listOf("--to", "v9.9.9")) }
        assertFalse(ok, out)
        assertTrue(out.contains("sha256 verification FAILED for splice-launch"), out)
        assertEquals(0, stagingDirs(home))
        assertEquals("old-jar", read(home, "splice.jar"))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a failed wrapper refresh activates nothing and restores every pointer`(@TempDir home: Path) {
        val intact = flatInstall(home)
        pristine(home)
        val share = home.resolve("share")
        val perms = Files.getPosixFilePermissions(share)
        Files.setPosixFilePermissions(share, PosixFilePermissions.fromString("r-x------"))
        try {
            val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9")) }
            assertFalse(ok, out)
            assertTrue(out.contains("activating 9.9.9 failed"), out)
        } finally {
            Files.setPosixFilePermissions(share, perms)
        }
        assertEquals(INSTALLED, link(home, "current"))
        assertFalse(Files.exists(home.resolve("share/releases/previous"), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.isSymbolicLink(home.resolve("share/splice.jar")), "the live jar is untouched")
        assertEquals("old-jar", read(home, "splice.jar"))
        assertEquals(STOCK, read(home, "splice-launch"))
        assertEquals(0, unitRestarts + verbRestarts)
        assertIntact(intact)
    }

    @Test
    fun `a fetch that fails is refused by its class, an absent asset by its absence`(@TempDir home: Path) {
        flatInstall(home)
        val remote = "https://example.invalid/releases/download/v9.9.9"
        val forbidden = UpgradeFetch { throw UpgradeFetchFailed("HTTP 403 (forbidden)") }
        val (ok, out) = captured { command(home, remote, fetch = forbidden).upgrade(emptyList()) }
        assertFalse(ok)
        assertTrue(out.contains("fetching sha256sums.txt from $remote failed: HTTP 403 (forbidden)"), out)
        assertFalse(out.contains("no sha256sums.txt at"), "a refusal is not an absence: $out")
        val empty = Files.createDirectories(home.resolve("empty")).toUri().toString().trimEnd('/')
        val (absent, out2) = captured { command(home, empty).upgrade(emptyList()) }
        assertFalse(absent)
        assertTrue(out2.contains("no sha256sums.txt at $empty"), out2)
        assertEquals("old-jar", read(home, "splice.jar"))
        assertEquals(0, stagingDirs(home))
    }

    @Test
    fun `a nested upgrade on the same JVM cannot wait on its own independent file lock`(
        @TempDir home: Path,
    ) {
        flatInstall(home)
        val lockFile = Files.createDirectories(home.resolve("share/releases")).resolve(".upgrade.lock")
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                val (ok, out) = captured { command(home, release(home)).upgrade(emptyList()) }
                assertFalse(ok)
                assertTrue(out.contains("already owns the release lock"), out)
                assertEquals(0, stagingDirs(home), "refused before fetching")
                assertEquals("old-jar", read(home, "splice.jar"))
            }
        }
        assertEquals(0, command(home, release(home)).upgrade(emptyList()), "the lock is free again")
        assertEquals("9.9.9", link(home, "current"))
    }
}
