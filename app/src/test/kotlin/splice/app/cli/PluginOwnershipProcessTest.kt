// `splice plugin install` and `uninstall` beside files Splice does not own: a linked folder inside the managed plugin
// leads to somebody else's files, and a retired skill that cannot be removed is said and removed by the next run.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val MANAGED = "<!-- splice-managed: splice-plugin -->\n"

class PluginOwnershipProcessTest {

    @Test
    fun `a linked skills folder in the managed plugin keeps the files it leads to`(@TempDir tmp: Path) {
        val splice = SpliceVerb(tmp)
        val installed = splice.run("plugin", "install")
        assertEquals(0, installed.exit, installed.output)
        val skills = splice.home.resolve(".claude/skills/splice/skills")
        val elsewhere = tmp.resolve("my-skills")
        Files.move(skills, elsewhere)
        Files.createSymbolicLink(skills, elsewhere)
        val note = elsewhere.resolve("splice/SKILL.md")
        Files.writeString(note, "my own skill")

        val again = splice.run("plugin", "install")
        assertEquals("my own skill", Files.readString(note), again.output)
        val removed = splice.run("plugin", "uninstall")

        assertEquals("my own skill", Files.readString(note), removed.output)
        assertTrue("Skipped ${skills.parent}" in removed.output, removed.output)
    }

    @Test
    fun `a linked references folder in an agent skill keeps the files it leads to`(@TempDir tmp: Path) {
        val splice = SpliceVerb(tmp)
        val installed = splice.run("plugin", "install")
        assertEquals(0, installed.exit, installed.output)
        val references = splice.home.resolve(".agents/skills/splice/references")
        val elsewhere = tmp.resolve("my-references")
        Files.move(references, elsewhere)
        Files.createSymbolicLink(references, elsewhere)
        val note = elsewhere.resolve("cli-and-api.md")
        Files.writeString(note, "my own reference")

        val again = splice.run("plugin", "install")
        assertEquals("my own reference", Files.readString(note), again.output)
        val removed = splice.run("plugin", "uninstall")

        assertEquals("my own reference", Files.readString(note), removed.output)
    }

    @Test
    fun `a retired skill that cannot be removed is said and goes on the next run`(@TempDir tmp: Path) {
        val splice = SpliceVerb(tmp)
        val retired = splice.home.resolve(".agents/skills/splice-usage")
        val references = Files.createDirectories(retired.resolve("references"))
        Files.writeString(retired.resolve("SKILL.md"), MANAGED)
        Files.writeString(references.resolve("cli-and-api.md"), "old")

        Files.setPosixFilePermissions(references, PosixFilePermissions.fromString("r-xr-xr-x"))
        val installed: VerbRan
        val removed: VerbRan
        try {
            installed = splice.run("plugin", "install")
            removed = splice.run("plugin", "uninstall")
        } finally {
            Files.setPosixFilePermissions(references, PosixFilePermissions.fromString("rwxr-xr-x"))
        }

        assertEquals(1, installed.exit, installed.output)
        assertTrue("failed to install at $retired" in installed.output, installed.output)
        assertEquals(1, removed.exit, removed.output)
        assertTrue("failed to remove from $retired" in removed.output, removed.output)

        val again = splice.run("plugin", "install")
        assertEquals(0, again.exit, again.output)
        assertFalse(Files.exists(retired), again.output)
    }
}
