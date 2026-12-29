package splice.storage.compaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.compaction.CompactionConfig
import splice.core.compaction.CompactionModelConfig
import splice.core.compaction.CompactionProjectConfig
import splice.core.compaction.CompactionScope
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class CompactionInstructionsTest {
    @TempDir
    lateinit var temp: Path

    // why: a file rule's source names the file by real path. A Mac's temp folder is under /var, a link to
    // /private/var, so the topology directory is its real path, as a loaded topology's is.
    private val tmp: Path by lazy { temp.toRealPath() }

    @Test
    fun `a project path may start with a tilde or be relative to the topology directory`() {
        val home = Paths.get(System.getProperty("user.home"))
        val resolver = CompactionInstructions(
            CompactionConfig(
                project = listOf(
                    CompactionProjectConfig("~/compaction-tilde-test", instructions = "home"),
                    CompactionProjectConfig("relative-project", instructions = "relative"),
                ),
            ),
            tmp,
        )
        assertEquals("home", resolver.resolve("astra", home.resolve("compaction-tilde-test/src")).text)
        assertEquals("relative", resolver.resolve("astra", tmp.resolve("relative-project")).text)
        assertNull(resolver.resolve("astra", tmp).text, "the topology directory itself matches neither")
    }

    @Test
    fun `longest matching project path wins within a scope`() {
        val root = tmp.resolve("repo")
        val nested = root.resolve("service")
        val resolver = CompactionInstructions(
            CompactionConfig(
                project = listOf(
                    CompactionProjectConfig(root.toString(), instructions = "root"),
                    CompactionProjectConfig(nested.toString(), instructions = "nested"),
                ),
            ),
            tmp,
        )

        val resolved = resolver.resolve("astra", nested.resolve("src"))
        assertEquals("nested", resolved.text)
        assertEquals("project:$nested", resolved.source)
    }

    @Test
    fun `missing text at a matching scope inherits the next configured scope`() {
        val root = tmp.resolve("repo")
        val resolver = CompactionInstructions(
            CompactionConfig(
                instructions = "global",
                model = listOf(CompactionModelConfig("astra", instructions = "model")),
                project = listOf(CompactionProjectConfig(root.toString(), "astra")),
            ),
            tmp,
        )

        assertEquals("model", resolver.resolve("astra", root).text)
    }

    @Test
    fun `absent configuration preserves the client default`() {
        val resolved = CompactionInstructions(configDir = tmp).resolve("astra", tmp)
        assertNull(resolved.text)
        assertEquals(CompactionScope.CLIENT, resolved.scope)
        assertEquals("client", resolved.source)
    }

    /** `file =` text is read again when the file changes, so an edit is live at the next
     *  compaction without a restart; a file that becomes unreadable disables the rule as at boot. */
    @Test
    fun `an edited instructions file is picked up on the next resolve without a restart - review 2026-09-14`() {
        val file = tmp.resolve("live.txt")
        Files.writeString(file, "first")
        val reads = mutableListOf<Path>()
        val resolver = CompactionInstructions(
            CompactionConfig(file = "live.txt"),
            tmp,
            readFile = { path ->
                reads.add(path)
                Files.readString(path)
            },
        )
        assertEquals("first", resolver.resolve("astra", null).text)
        assertEquals("first", resolver.resolve("astra", null).text)
        assertEquals(1, reads.size, "unchanged file: no re-read")
        Files.writeString(file, "second")
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000))
        assertEquals("second", resolver.resolve("astra", null).text)
        assertEquals(2, reads.size)
        Files.delete(file)
        assertNull(resolver.resolve("astra", null).text, "gone: disabled, as it would have been at boot")
        assertTrue(resolver.resolve("astra", null).source.endsWith("unreadable"))

        // Edited while it is being read: the next compaction reads the edit.
        Files.writeString(file, "third")
        val edited = CompactionInstructions(
            CompactionConfig(file = "live.txt"),
            tmp,
            readFile = { path ->
                Files.readString(path).also {
                    Files.writeString(path, "fourth")
                    val later = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 9_000)
                    Files.setLastModifiedTime(path, later)
                }
            },
        )
        assertEquals("fourth", edited.resolve("astra", null).text)
    }

    /** Claude Code records getcwd (symlinks resolved); a project configured through a symlink must
     *  still match (review 2026-09-14). */
    @Test
    fun `a project configured through a symlink matches the physical cwd Claude Code records`() {
        val physical = Files.createDirectories(tmp.resolve("data").resolve("proj"))
        Files.createDirectories(physical.resolve("src"))
        val link = Files.createSymbolicLink(tmp.resolve("proj-link"), physical)
        val resolver = CompactionInstructions(
            CompactionConfig(
                instructions = "global",
                project = listOf(CompactionProjectConfig(link.toString(), instructions = "project")),
            ),
            tmp,
        )
        assertEquals("project", resolver.resolve("astra", physical.resolve("src")).text)
        assertEquals("project", resolver.resolve("astra", link.resolve("src")).text)
        assertEquals("global", resolver.resolve("astra", tmp.resolve("elsewhere")).text)
    }

    @Test
    fun `an unreadable selected file degrades to the untouched client request`() {
        val logs = mutableListOf<String>()
        val resolver = CompactionInstructions(
            CompactionConfig(
                instructions = "global",
                model = listOf(CompactionModelConfig("astra", file = "missing.txt")),
            ),
            tmp,
            log = logs::add,
        )

        val resolved = resolver.resolve("astra", tmp)
        assertNull(resolved.text)
        assertTrue(resolved.source.endsWith("unreadable"), resolved.source)
        assertEquals(2, logs.size, "said when the table is built and again when a compaction asks: $logs")
        assertEquals(1, resolver.unreadable().size)

        Files.writeString(tmp.resolve("missing.txt"), "back")
        val back = resolver.resolve("astra", tmp)
        assertEquals("back", back.text, "a file that comes back is read without a restart")
        assertTrue(back.source.endsWith("missing.txt"), back.source)
    }

    @Test
    fun `ambiguous sources are rejected at the config boundary`() {
        assertThrows(IllegalArgumentException::class.java) {
            CompactionInstructions(
                CompactionConfig(instructions = "inline", file = "also.txt"),
                tmp,
            )
        }
    }
}
