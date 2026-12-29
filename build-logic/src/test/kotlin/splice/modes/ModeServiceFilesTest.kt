// The red-green proof that a mode's ServiceLoader entry names its manifest's root handler, however TOML lets it be quoted.
package splice.modes

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ModeServiceFilesTest(@param:TempDir private val dir: Path) {
    /** What the service file holds for a mode whose manifest is [toml], or null when none is written. */
    private fun service(toml: String): String? {
        val task = ProjectBuilder.builder().withProjectDir(dir.toFile()).build()
            .tasks.register("modeService", ModeServiceFiles::class.java).get()
        task.manifest.set(Files.writeString(dir.resolve("mode.toml"), toml).toFile())
        task.folder.set("sample")
        task.output.set(dir.resolve("out").toFile())
        task.write()
        val service = dir.resolve("out/META-INF/services/splice.modes.api.Mode")
        return if (Files.exists(service)) Files.readString(service) else null
    }

    @Test
    fun `a handler in double or single quotes is written, with a comment after it`() {
        assertEquals("a.Sample\n", service("name = \"sample\"\nhandler = \"a.Sample\" # it's here\n[heads]\n"))
        assertEquals("a.Sample\n", service("name = 'sample'\nhandler = 'a.Sample'\n"))
    }

    @Test
    fun `a handler under a table is that table's key`() {
        assertEquals(null, service("name = \"sample\"\n[hooks]\nhandler = \"a.Sample\"\n"))
    }

    @Test
    fun `a handler line inside a multi-line string is text`() {
        val quotes = "\"\"\""
        val toml = "summary = $quotes\nhandler = \"a.Wrong\"\n[x]\n$quotes\nhandler = \"a.Right\"\n"
        assertEquals("a.Right\n", service(toml))
        assertEquals("a.Right\n", service(toml.replace(quotes, "'''")))
    }
}
