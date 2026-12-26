// Same-version rollback build verification: confirms the serving daemon loaded the saved jar's
// compiled build stamp in a new process, and puts the links back when confirmation fails.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

internal class UpgradeRollbackBuildTest : UpgradeRig() {

    @Test
    fun `rollback selects the previous build and checks its reported version, not its folder name`(
        @TempDir home: Path,
    ) {
        checkRollbackBuild(home, expected = true)
    }

    @Test
    fun `a ready daemon running the wrong build of the same version never confirms rollback`(@TempDir home: Path) {
        checkRollbackBuild(home, expected = false)
    }

    @Test
    fun `the unchanged daemon cannot confirm a rollback even if it reports the saved fingerprint`(
        @TempDir home: Path,
    ) {
        fixedServingPid = 71L
        checkRollbackBuild(home, expected = false, reportedStamp = FixtureBuildStamp.VALUE)
    }

    private fun checkRollbackBuild(
        home: Path,
        expected: Boolean,
        reportedStamp: String = if (expected) FixtureBuildStamp.VALUE else "f".repeat(64),
    ) {
        flatInstall(home)
        val share = home.resolve("share")
        val slots = Files.createDirectories(share.resolve("releases"))
        val saved = "$INSTALLED+rollback.ABC12345"
        listOf(INSTALLED to "new-jar", saved to "old-jar").forEach { (slot, bytes) ->
            val dir = Files.createDirectory(slots.resolve(slot))
            Files.writeString(dir.resolve("splice.jar"), bytes)
            Files.writeString(dir.resolve("splice-launch"), if (slot == saved) STOCK else NEWER)
        }
        Files.writeString(share.resolve("splice.jar"), "new-jar")
        Files.writeString(share.resolve("splice-launch"), NEWER)
        Files.createSymbolicLink(slots.resolve("current"), Path.of(INSTALLED))
        Files.createSymbolicLink(slots.resolve("previous"), Path.of(saved))
        val jar = slots.resolve(saved).resolve("splice.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { archive ->
            archive.putNextEntry(JarEntry("splice/app/ApplicationArtifactFingerprint.class"))
            val stamp = requireNotNull(javaClass.getResourceAsStream("FixtureBuildStamp.class"))
            stamp.use { it.copyTo(archive) }
        }
        reportedVersion = INSTALLED
        servingVersion = { INSTALLED }
        servingBuild = "compiled-artifact-inputs-sha256:$reportedStamp"
        val (ok, out) = captured { command(home, "").upgrade(listOf("--rollback", "--now")) }
        assertEquals(expected, ok, out)
        if (expected) {
            assertEquals(-1L, Files.mismatch(jar, share.resolve("splice.jar")))
            assertEquals(STOCK, read(home, "splice-launch"))
            assertEquals(saved, link(home, "current"))
            assertEquals(INSTALLED, link(home, "previous"))
        } else {
            assertTrue("could not confirm the saved build" in out, out)
            assertEquals("new-jar", read(home, "splice.jar"))
            assertEquals(NEWER, read(home, "splice-launch"))
            assertEquals(INSTALLED, link(home, "current"))
            assertEquals(saved, link(home, "previous"))
            assertFalse(UpgradeLayout(env(home, "")).rejected.has(INSTALLED), out)
        }
    }

    @Test
    fun `a failed upgrade out of a saved slot restarts its jar by reported version`(@TempDir home: Path) {
        flatInstall(home)
        val share = home.resolve("share")
        val saved = "$INSTALLED+rollback.ABC12345"
        val dir = Files.createDirectories(share.resolve("releases/$saved"))
        Files.copy(share.resolve("splice.jar"), dir.resolve("splice.jar"))
        Files.copy(share.resolve("splice-launch"), dir.resolve("splice-launch"))
        Files.createSymbolicLink(dir.resolveSibling("current"), Path.of(saved))
        offlineVersion = reportedVersion
        servingVersion = { if (link(it, "current") == saved) INSTALLED else reportedVersion }
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--now")) }
        assertFalse(ok, out)
        assertEquals(saved, link(home, "current"))
        assertTrue("restarted, serving $INSTALLED\n" in out, out)
    }

    @Test
    fun `upgrading out of a same-version rollback slot requires a new PID serving the candidate build`(
        @TempDir home: Path,
    ) {
        flatInstall(home)
        val share = home.resolve("share")
        val saved = "$INSTALLED+rollback.ABC12345"
        val dir = Files.createDirectories(share.resolve("releases/$saved"))
        Files.copy(share.resolve("splice.jar"), dir.resolve("splice.jar"))
        Files.copy(share.resolve("splice-launch"), dir.resolve("splice-launch"))
        Files.createSymbolicLink(dir.resolveSibling("current"), Path.of(saved))
        val stampClass = requireNotNull(javaClass.getResourceAsStream("FixtureBuildStamp.class")).use { it.readBytes() }
        val candidateJar = ByteArrayOutputStream().apply {
            JarOutputStream(this).use { archive ->
                archive.putNextEntry(JarEntry("splice/app/ApplicationArtifactFingerprint.class"))
                archive.write(stampClass)
            }
        }.toByteArray()
        val releaseDir = Files.createDirectories(home.resolve("release"))
        val assets = mapOf("splice.jar" to candidateJar, "splice-launch" to NEWER.toByteArray())
        assets.forEach { (name, bytes) -> Files.write(releaseDir.resolve(name), bytes) }
        Files.writeString(
            releaseDir.resolve("sha256sums.txt"),
            assets.entries.joinToString("") { (name, bytes) -> "${sha(bytes)}  $name\n" },
        )
        val base = releaseDir.toUri().toString().trimEnd('/')
        reportedVersion = INSTALLED
        servingVersion = { INSTALLED }

        // Unchanged PID cannot confirm a same-version upgrade even if the fingerprint matches.
        fixedServingPid = 71L
        servingBuild = "compiled-artifact-inputs-sha256:${FixtureBuildStamp.VALUE}"
        val (unchangedOk, unchangedOut) = captured {
            command(home, base).upgrade(listOf("--to", "v$INSTALLED", "--now"))
        }
        assertFalse(unchangedOk, unchangedOut)
        assertTrue("could not confirm the saved build" in unchangedOut, unchangedOut)
        assertEquals(saved, link(home, "current"))

        // A new PID serving the wrong build stamp is also rejected and put back.
        fixedServingPid = null
        servingBuild = "compiled-artifact-inputs-sha256:${"f".repeat(64)}"
        val (wrongOk, wrongOut) = captured { command(home, base).upgrade(listOf("--to", "v$INSTALLED", "--now")) }
        assertFalse(wrongOk, wrongOut)
        assertTrue("could not confirm the saved build" in wrongOut, wrongOut)
        assertEquals(saved, link(home, "current"))

        // A new PID serving the candidate's build stamp confirms and activates the upgrade.
        servingBuild = "compiled-artifact-inputs-sha256:${FixtureBuildStamp.VALUE}"
        val (ok, out) = captured { command(home, base).upgrade(listOf("--to", "v$INSTALLED", "--now")) }
        assertTrue(ok, out)
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals(saved, link(home, "previous"))
    }
}

private object FixtureBuildStamp {
    const val VALUE = "abcde012abcde012abcde012abcde012abcde012abcde012abcde012abcde012"
}
