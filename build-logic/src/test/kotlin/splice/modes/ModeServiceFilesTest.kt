// The red-green proof that a mode's ServiceLoader entry names its manifest's root handler, however TOML lets it be quoted.
// One real build writes the entry of every manifest below.
package splice.modes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.testing.ScratchBuild
import java.nio.file.Files
import java.nio.file.Path

private const val BASIC_QUOTES = "\"\"\""
private const val TEXT_THEN_HANDLER =
    "summary = $BASIC_QUOTES\nhandler = \"a.Wrong\"\n[x]\n$BASIC_QUOTES\nhandler = \"a.Right\"\n"

private const val SCRIPT = """
file("modes").listFiles()!!.forEach { mode ->
    tasks.register<splice.modes.ModeServiceFiles>(mode.name) {
        manifest.set(mode.resolve("mode.toml"))
        folder.set(mode.name)
        output.set(layout.buildDirectory.dir(mode.name))
    }
}
"""

class ModeServiceFilesTest(@param:TempDir private val dir: Path) {
    /** What the build wrote as [mode]'s service file, or null when it wrote none. */
    private fun service(mode: String): String? {
        val service = dir.resolve("build/$mode/META-INF/services/splice.modes.api.Mode")
        return if (Files.exists(service)) Files.readString(service) else null
    }

    @Test
    fun `a build writes the root handler in either quotes, and neither a table's key nor a line of text`() {
        val manifests = mapOf(
            "doubleQuotes" to "name = \"sample\"\nhandler = \"a.Sample\" # it's here\n[heads]\n",
            "singleQuotes" to "name = 'sample'\nhandler = 'a.Sample'\n",
            "underTable" to "name = \"sample\"\n[hooks]\nhandler = \"a.Sample\"\n",
            "basicText" to TEXT_THEN_HANDLER,
            "literalText" to TEXT_THEN_HANDLER.replace(BASIC_QUOTES, "'''"),
        )
        manifests.forEach { (mode, toml) ->
            Files.writeString(Files.createDirectories(dir.resolve("modes/$mode")).resolve("mode.toml"), toml)
        }

        val build = ScratchBuild(dir, ModeServiceFiles::class.java, SCRIPT).run(manifests.keys)

        assertEquals(0, build.status, build.output)
        val written = mapOf(
            "doubleQuotes" to "a.Sample\n",
            "singleQuotes" to "a.Sample\n",
            "underTable" to null,
            "basicText" to "a.Right\n",
            "literalText" to "a.Right\n",
        )
        assertEquals(written, manifests.keys.associateWith(::service))
    }
}
