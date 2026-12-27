// DR-66 absence-class arms for TopologyLoader.loadOrMaterialize: the exists() pre-gate plus a
// truncating write treated everything unseen as first-run — a dangling dotfiles symlink got the
// starter written THROUGH it into the operator's target, an existing splice.toml behind a denied
// parent was one recovered access away from a starter clobber, and a concurrent creator between
// check and write lost its file. CREATE_NEW closes the race by construction; these arms pin the
// two deterministic faces.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class TopologyLoaderAbsenceTest {

    // Status-quo PIN, not a red-proof (codex replay 2026-08-31): the pre-fix loader also threw
    // here — from its starter-write attempt — so both sides abort; what this pins is that the
    // operator's file stays byte-intact and no starter appears, the never-below-status-quo floor.
    @Test
    fun `an existing splice-toml behind a denied parent aborts intact`(@TempDir tmp: Path) {
        val dir = Files.createDirectories(tmp.resolve("cfg"))
        val file = dir.resolve("splice.toml")
        val precious = "# operator topology - must survive\n"
        Files.writeString(file, precious)
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"))
        try {
            assertThrows(IOException::class.java) { TopologyLoader.loadOrMaterializeWithDigest(file) }
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals(precious, Files.readString(file), "an unreadable existing topology is never clobbered")
    }

    // DR-66 redo (codex replay): the no-concurrent-clobber invariant, pinned on the production
    // path. The seam plants a foreign topology AFTER the proven-absence read and BEFORE the
    // claim, then delegates to the real ExclusiveStarterWrite — which must LOSE, and the
    // winner's bytes must be what gets loaded. A truncating claim (the CREATE_NEW-removal
    // mutant) overwrites the winner and reds both assertions.
    @Test
    fun `a concurrent creator between proven absence and the claim wins`(@TempDir tmp: Path) {
        val file = tmp.resolve("cfg").resolve("splice.toml")
        val foreign = "[daemon]\ncontrol_port = 4242\n"
        val interleaved = splice.topology.StarterWrite { path, starter ->
            Files.writeString(path, foreign)
            splice.topology.ExclusiveStarterWrite.claim(path, starter)
        }

        val loaded = TopologyLoader.loadOrMaterializeWithDigest(file, interleaved)

        assertEquals(foreign, Files.readString(file), "the winner's file survives the claim")
        val foreignDigest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(foreign.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(foreignDigest, loaded.digest, "the winner's bytes are what got loaded back")
    }
}
