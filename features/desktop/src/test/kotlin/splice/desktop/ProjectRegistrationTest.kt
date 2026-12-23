// NEW: Dec 22, 2026 — the daemon asks one ProjectRegistration for its whole life, so each change to the operator's
// config has to show in that same object's next answer.
package splice.desktop

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class ProjectRegistrationTest {
    @Test
    fun `a folder is trusted only while the config grants it and only the operator can write the config`(
        @TempDir tmp: Path,
    ) {
        val home = mode(Files.createDirectory(tmp.resolve("home")), "rwx------").toRealPath()
        val project = Files.createDirectory(tmp.resolve("project")).toRealPath()
        val config = home.resolve(".claude.json")
        val registration = ProjectRegistration(home)
        assertFalse(registration.granted(project), "no config")
        mode(Files.writeString(config, granting(project, true)), "rw-------")
        assertTrue(registration.granted(project), "granted")
        assertFalse(registration.granted(home), "another folder")
        mode(config, "rw-rw-r--")
        assertFalse(registration.granted(project), "others can write the config")
        mode(config, "rw-------")
        assertTrue(registration.granted(project), "only the operator can write it again")
        Files.writeString(config, granting(project, false))
        assertFalse(registration.granted(project), "withdrawn")
        Files.writeString(config, granting(project, true))
        assertTrue(registration.granted(project), "granted again")
        Files.writeString(config, "{")
        assertFalse(registration.granted(project), "malformed")
        Files.delete(config)
        assertFalse(registration.granted(project), "gone")
    }

    private fun granting(project: Path, accepted: Boolean): String =
        """{"projects":{"$project":{"hasTrustDialogAccepted":$accepted}}}"""

    private fun mode(path: Path, permissions: String): Path =
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
}
